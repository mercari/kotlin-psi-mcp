package com.mercari.psi.mcp.tools

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.changes.Change
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vcs.changes.LocalChangeList
import com.intellij.openapi.vcs.changes.VcsDirtyScopeManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import java.io.File

private val changelistGson = Gson()

internal const val CHANGELIST_UPDATE_TIMEOUT_SECONDS = 10L

/** A full rescan (see [refreshFromDisk]) runs VCS status over every root, so it gets a longer budget. */
internal const val CHANGELIST_FULL_REFRESH_TIMEOUT_SECONDS = 30L

internal const val CHANGELISTS_DISABLED_MESSAGE =
    "Changelists are turned off in this IDE, so the changelist tools cannot work. They are off when Git's " +
        "staging area is enabled (Settings ▸ Version Control ▸ Git ▸ \"Enable staging area\") or the " +
        "'vcs.disable.changelists' registry key is set. Turn changelists back on and retry."

/**
 * Blocks (bounded) until the ChangeListManager has processed pending dirty scopes. Never call on the EDT.
 * Returns false if the update did not finish within [timeoutSeconds]; the manager's state is then stale
 * and callers must not act on it.
 */
internal fun awaitChangeListUpdate(
    clm: ChangeListManager,
    timeoutSeconds: Long = CHANGELIST_UPDATE_TIMEOUT_SECONDS
): Boolean {
    val latch = java.util.concurrent.CountDownLatch(1)
    clm.invokeAfterUpdate(false) { latch.countDown() }
    return latch.await(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS)
}

/** The error returned when [awaitChangeListUpdate] times out. */
internal fun changelistUpdateTimeoutError(timeoutSeconds: Long = CHANGELIST_UPDATE_TIMEOUT_SECONDS): String =
    changelistError(
        "Timed out after ${timeoutSeconds}s waiting for the IDE to refresh VCS status; " +
            "changelist state may be stale. Retry once the IDE has finished updating."
    )

/**
 * Picks up edits made outside the IDE before the lists are read. Waiting alone is not enough: the
 * VFS only learns about external edits on its next refresh, and the ChangeListManager skips an
 * update whose dirty scope is empty. So refresh every VCS root synchronously, then mark the whole
 * project dirty, so the update that [awaitChangeListUpdate] waits for rescans it. Never call on the EDT.
 */
internal fun refreshFromDisk(project: Project) {
    val roots = ProjectLevelVcsManager.getInstance(project).allVcsRoots.mapNotNull { it.path }
    if (roots.isNotEmpty()) VfsUtil.markDirtyAndRefresh(false, true, true, *roots.toTypedArray())
    VcsDirtyScopeManager.getInstance(project).markEverythingDirty()
}

/** `{"success":false,"error":...}` — the uniform failure shape (see ARCHITECTURE.md). */
internal fun changelistError(message: String): String =
    changelistGson.toJson(linkedMapOf("success" to false, "error" to message))

internal data class ChangelistFile(val path: String, val status: String)

internal data class ChangelistInfo(
    val name: String,
    val comment: String,
    val isActive: Boolean,
    val fileCount: Int,
    val files: List<ChangelistFile>?
)

/**
 * Resolves the served project, or returns the ready-to-return JSON error. Changelist
 * tools never touch the index, so no dumb-mode guard is applied.
 *
 * Fails when changelists are turned off: the manager then reports one blank default list and
 * rejects every change, so no tool could do what it advertises.
 *
 * With [fullRefresh], edits made outside the IDE are picked up first (see [refreshFromDisk]); tools
 * whose result depends on every file's current state (listing, choosing the active list) pass it.
 */
internal inline fun withChangelistManager(
    fullRefresh: Boolean = false,
    block: (Project, ChangeListManager) -> String
): String {
    val project = servedProject()
    noProjectError(project)?.let { return it }
    project!!
    val clm = ChangeListManager.getInstance(project)
    if (!clm.areChangeListsEnabled()) return changelistError(CHANGELISTS_DISABLED_MESSAGE)
    // Bring the lists up to date with what is on disk. Must not run on the EDT.
    if (!ApplicationManager.getApplication().isDispatchThread) {
        val timeout = if (fullRefresh) CHANGELIST_FULL_REFRESH_TIMEOUT_SECONDS else CHANGELIST_UPDATE_TIMEOUT_SECONDS
        if (fullRefresh) refreshFromDisk(project)
        if (!awaitChangeListUpdate(clm, timeout)) return changelistUpdateTimeoutError(timeout)
    }
    return block(project, clm)
}

internal fun LocalChangeList.toInfo(project: Project, includeFiles: Boolean): ChangelistInfo {
    val files = changes.map { it.toFile(project) }.sortedBy { it.path }
    return ChangelistInfo(
        name = name,
        comment = comment.orEmpty(),
        isActive = isDefault,
        fileCount = files.size,
        files = if (includeFiles) files else null
    )
}

private fun Change.toFile(project: Project): ChangelistFile {
    val path = (afterRevision ?: beforeRevision)?.file?.path.orEmpty()
    return ChangelistFile(relativeToProject(project, path), type.name)
}

internal fun relativeToProject(project: Project, absolutePath: String): String {
    val base = project.basePath ?: return absolutePath
    return if (absolutePath.startsWith("$base/")) absolutePath.removePrefix("$base/") else absolutePath
}

internal fun resolveProjectPath(project: Project, path: String): String =
    if (File(path).isAbsolute) path else File(project.basePath.orEmpty(), path).path

internal fun findVirtualFile(project: Project, path: String): VirtualFile? =
    LocalFileSystem.getInstance().refreshAndFindFileByPath(resolveProjectPath(project, path).replace('\\', '/'))

internal fun JsonObject.stringArg(key: String): String? =
    get(key)?.takeIf { !it.isJsonNull }?.asString?.trim()?.takeIf { it.isNotEmpty() }

internal fun JsonObject.boolArg(key: String, default: Boolean = false): Boolean =
    get(key)?.takeIf { !it.isJsonNull }?.asBoolean ?: default

internal fun nameSchema(description: String): Map<String, Any> =
    mapOf("type" to "string", "description" to description)

internal fun boolSchema(description: String, default: Boolean): Map<String, Any> =
    mapOf("type" to "boolean", "description" to description, "default" to default)
