package com.mercari.psi.mcp.tools

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.FilePath
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.VcsDirtyScopeManager
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.vcsUtil.VcsUtil

class MoveToChangelistTool : Tool {
    private val gson = Gson()
    private val logger = Logger.getInstance(MoveToChangelistTool::class.java)

    /** A requested path: its VirtualFile if it exists on disk, otherwise its FilePath (e.g. a tracked deletion). */
    private data class Resolved(val path: String, val file: VirtualFile?, val missing: FilePath?)

    private companion object {
        /** How long to wait for the VCS to classify a file that looks neither changed nor unversioned. */
        val UNTRACKED_SETTLE_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        const val UNTRACKED_POLL_MILLIS = 250L
    }

    private fun missingFilePath(project: Project, path: String): FilePath =
        VcsUtil.getFilePath(resolveProjectPath(project, path).replace('\\', '/'), false)

    private data class Response(
        val success: Boolean,
        val changelist: String,
        val moved: List<String>,
        val skipped: Map<String, String>
    )

    override fun getDescription(): String =
        "Move files into an IDE changelist. Files must already have uncommitted changes; unversioned files are only " +
        "handled when 'add_unversioned' is true (they are added to VCS tracking). Paths are project-relative or absolute. " +
        "Tracked deletions (files no longer on disk) can be moved too. Files that are unchanged, missing without a " +
        "tracked change, or that fail to be added to VCS are reported in 'skipped' rather than failing the call."

    override fun getInputSchema(): Map<String, Any> = mapOf(
        "type" to "object",
        "properties" to mapOf(
            "paths" to mapOf(
                "type" to "array",
                "items" to mapOf("type" to "string"),
                "description" to "Files to move."
            ),
            "name" to nameSchema("Target changelist name."),
            "create_if_missing" to boolSchema("Create the changelist if it does not exist. Defaults to false.", false),
            "add_unversioned" to boolSchema("Add unversioned files to VCS and place them in the changelist. Defaults to false.", false)
        ),
        "required" to listOf("paths", "name")
    )

    override fun execute(arguments: JsonObject): String {
        return try {
            val name = arguments.stringArg("name") ?: return changelistError("Missing 'name'")
            val paths = arguments.getAsJsonArray("paths")?.map { it.asString }?.filter { it.isNotBlank() }
            if (paths.isNullOrEmpty()) return changelistError("Missing 'paths'")
            withChangelistManager { project, clm ->
                val target = clm.findChangeList(name)
                    ?: if (arguments.boolArg("create_if_missing")) clm.addChangeList(name, null)
                    else return@withChangelistManager changelistError("Changelist '$name' not found")

                val addUnversioned = arguments.boolArg("add_unversioned")
                val changes = LinkedHashMap<Change, String>()
                val skipped = LinkedHashMap<String, String>()
                val toAdd = LinkedHashMap<VirtualFile, String>()
                val dirtyScopes = VcsDirtyScopeManager.getInstance(project)
                // A tracked deletion has a Change but no VirtualFile, so files absent from disk are
                // looked up by FilePath instead. New/edited files keep the VFS refresh in findVirtualFile.
                val resolved = paths.map { path ->
                    val vf = findVirtualFile(project, path)
                    Resolved(path, vf, if (vf == null) missingFilePath(project, path) else null)
                }
                // The IDE may not have noticed new/edited/deleted files yet; mark them dirty and wait for the update.
                resolved.forEach { r ->
                    r.file?.let { dirtyScopes.fileDirty(it) } ?: r.missing?.let { dirtyScopes.fileDirty(it) }
                }
                if (!awaitChangeListUpdate(clm)) return@withChangelistManager changelistUpdateTimeoutError()
                // Git learns about brand-new files from its untracked-files list, which refreshes on its own
                // schedule (about a second in practice), so a just-created file can look neither changed nor
                // unversioned. Recheck such files for a bounded time before calling them unchanged.
                var unknown = resolved.mapNotNull { it.file }.filter { clm.getChange(it) == null && !clm.isUnversioned(it) }
                val settleDeadline = System.nanoTime() + UNTRACKED_SETTLE_NANOS
                while (unknown.isNotEmpty() && System.nanoTime() < settleDeadline) {
                    Thread.sleep(UNTRACKED_POLL_MILLIS)
                    unknown.forEach { dirtyScopes.fileDirty(it) }
                    if (!awaitChangeListUpdate(clm)) return@withChangelistManager changelistUpdateTimeoutError()
                    unknown = unknown.filter { clm.getChange(it) == null && !clm.isUnversioned(it) }
                }
                for (r in resolved) {
                    val vf = r.file
                    if (vf == null) {
                        val change = r.missing?.let { clm.getChange(it) }
                        if (change != null) changes[change] = r.path else skipped[r.path] = "file not found"
                        continue
                    }
                    val change = clm.getChange(vf)
                    when {
                        change != null -> changes[change] = r.path
                        clm.isUnversioned(vf) ->
                            if (addUnversioned) toAdd[vf] = r.path else skipped[r.path] = "unversioned (pass add_unversioned=true)"
                        else -> skipped[r.path] = "no uncommitted changes"
                    }
                }

                if (changes.isNotEmpty()) clm.moveChangesTo(target, *changes.keys.toTypedArray())
                val moved = changes.values.toMutableList()
                if (toAdd.isNotEmpty()) {
                    val vcsManager = ProjectLevelVcsManager.getInstance(project)
                    val added = LinkedHashMap<VirtualFile, String>()
                    for ((vf, path) in toAdd) {
                        val env = vcsManager.getVcsFor(vf)?.checkinEnvironment
                        if (env == null) { skipped[path] = "no VCS for file"; continue }
                        // Failures such as a locked Git index come back as returned errors, not exceptions.
                        val errors = env.scheduleUnversionedFilesForAddition(listOf(vf)).orEmpty()
                        if (errors.isNotEmpty()) {
                            skipped[path] = "could not add to VCS: " + errors.joinToString("; ") { it.message.orEmpty() }
                            continue
                        }
                        dirtyScopes.fileDirty(vf)
                        added[vf] = path
                    }
                    if (added.isNotEmpty()) {
                        if (!awaitChangeListUpdate(clm)) {
                            return@withChangelistManager changelistError(
                                "Timed out after ${CHANGELIST_UPDATE_TIMEOUT_SECONDS}s waiting for the IDE to refresh " +
                                    "VCS status. Added to VCS but not moved: ${added.values.joinToString()}. " +
                                    "Already moved: ${moved.joinToString().ifEmpty { "none" }}. Retry to move them."
                            )
                        }
                        val newChanges = ArrayList<Change>()
                        for ((vf, path) in added) {
                            val change = clm.getChange(vf)
                            if (change == null) { skipped[path] = "added to VCS but no change found"; continue }
                            newChanges += change
                            moved += path
                        }
                        if (newChanges.isNotEmpty()) clm.moveChangesTo(target, *newChanges.toTypedArray())
                    }
                }

                gson.toJson(Response(true, name, moved, skipped))
            }
        } catch (e: Exception) {
            logger.error("Error in MoveToChangelistTool", e)
            changelistError("Internal error: ${e.message}")
        }
    }
}
