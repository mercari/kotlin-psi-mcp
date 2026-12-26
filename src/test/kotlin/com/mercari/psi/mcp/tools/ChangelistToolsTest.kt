package com.mercari.psi.mcp.tools

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.registry.Registry
import com.intellij.openapi.vcs.ProjectLevelVcsManager
import com.intellij.openapi.vcs.VcsDirectoryMapping
import com.intellij.openapi.vcs.changes.ChangeListManager
import com.intellij.openapi.vcs.changes.ChangeListManagerImpl
import com.intellij.openapi.vcs.changes.VcsDirtyScopeManager
import com.intellij.openapi.vcs.impl.ProjectLevelVcsManagerImpl
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.mercari.psi.mcp.PsiMcpServerManager
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit

/**
 * Runs the changelist tools in a headless IDE against a real Git repository, the way the HTTP
 * server calls them: on a pooled thread, with the EDT free to run the ChangeListManager's updates.
 *
 * Each test starts from a repo with three committed files (A.kt, B.kt, C.kt) and no changes.
 * Files are edited with java.io.File, i.e. "outside the IDE", the way an agent's edits arrive.
 */
class ChangelistToolsTest : HeavyPlatformTestCase() {

    private lateinit var root: File
    private lateinit var clm: ChangeListManagerImpl

    override fun setUp() {
        super.setUp()
        root = getOrCreateProjectBaseDir().toNioPath().toFile()
        git("init", "-q", "-b", "main")
        git("config", "user.email", "test@example.com")
        git("config", "user.name", "Test")
        git("config", "commit.gpgsign", "false")
        for (name in listOf("A", "B", "C")) File(root, "$name.kt").writeText("class $name\n")
        git("add", ".")
        git("commit", "-q", "-m", "init")

        VfsUtil.markDirtyAndRefresh(false, true, true, root)
        val vcsManager = ProjectLevelVcsManager.getInstance(project) as ProjectLevelVcsManagerImpl
        vcsManager.setDirectoryMappings(listOf(VcsDirectoryMapping(root.path, "Git")))
        vcsManager.waitForInitialized()
        clm = ChangeListManagerImpl.getInstanceImpl(project)
        clm.forceGoInTestMode()
        PsiMcpServerManager.getInstance().setSelectedProject(project)
        refreshChanges()
    }

    override fun tearDown() {
        try {
            if (::clm.isInitialized) clm.forceStopInTestMode()
        } catch (e: Throwable) {
            addSuppressedException(e)
        } finally {
            super.tearDown()
        }
    }

    // ---- list-changelists ----

    fun `test list shows a file edited outside the IDE right away`() {
        edit("A.kt")
        val result = call(ListChangelistsTool(), "{}")
        assertTrue(result.toString(), result.get("success").asBoolean)
        val active = result.lists().single { it.get("isActive").asBoolean }
        assertEquals(listOf("A.kt"), active.filePaths())
    }

    fun `test list reports unversioned files only when asked`() {
        File(root, "New.kt").writeText("class New\n")
        val without = call(ListChangelistsTool(), "{}")
        assertTrue(without.get("unversionedFiles") == null || without.get("unversionedFiles").isJsonNull)
        val with = call(ListChangelistsTool(), """{"include_unversioned":true}""")
        assertEquals(listOf("New.kt"), with.getAsJsonArray("unversionedFiles").map { it.asString })
    }

    // ---- create-changelist ----

    fun `test create refuses a duplicate name`() {
        val created = call(CreateChangelistTool(), """{"name":"Screen A"}""")
        assertTrue(created.toString(), created.get("success").asBoolean)
        val again = call(CreateChangelistTool(), """{"name":"Screen A"}""")
        assertFalse(again.get("success").asBoolean)
        assertTrue(again.error(), again.error().contains("already exists"))
    }

    // ---- move-to-changelist ----

    fun `test move puts a modified file in the list and skips a missing one`() {
        edit("A.kt")
        val result = call(
            MoveToChangelistTool(),
            """{"name":"Screen A","create_if_missing":true,"paths":["A.kt","missing.kt"]}"""
        )
        assertTrue(result.toString(), result.get("success").asBoolean)
        assertEquals(listOf("A.kt"), result.getAsJsonArray("moved").strings())
        assertEquals("file not found", result.getAsJsonObject("skipped").get("missing.kt").asString)
        assertEquals(listOf("A.kt"), filesIn("Screen A"))
    }

    fun `test move reports an unchanged file as skipped`() {
        val result = call(MoveToChangelistTool(), """{"name":"Screen A","create_if_missing":true,"paths":["B.kt"]}""")
        assertTrue(result.getAsJsonArray("moved").isEmpty)
        assertEquals("no uncommitted changes", result.getAsJsonObject("skipped").get("B.kt").asString)
    }

    fun `test move handles a tracked deletion`() {
        assertTrue(File(root, "B.kt").delete())
        val result = call(MoveToChangelistTool(), """{"name":"Screen A","create_if_missing":true,"paths":["B.kt"]}""")
        assertTrue(result.toString(), result.get("success").asBoolean)
        assertEquals(listOf("B.kt"), result.getAsJsonArray("moved").strings())
        assertEquals(listOf("B.kt"), filesIn("Screen A"))
    }

    fun `test move adds an unversioned file only with add_unversioned`() {
        File(root, "New.kt").writeText("class New\n")
        val skipped = call(MoveToChangelistTool(), """{"name":"Screen A","create_if_missing":true,"paths":["New.kt"]}""")
        assertTrue(skipped.getAsJsonArray("moved").isEmpty)
        assertTrue(skipped.getAsJsonObject("skipped").get("New.kt").asString.startsWith("unversioned"))

        val added = call(MoveToChangelistTool(), """{"name":"Screen A","paths":["New.kt"],"add_unversioned":true}""")
        assertTrue(added.toString(), added.get("success").asBoolean)
        assertEquals(listOf("New.kt"), added.getAsJsonArray("moved").strings())
        assertEquals(listOf("New.kt"), filesIn("Screen A"))
        assertTrue("New.kt should be staged", git("diff", "--cached", "--name-only").lines().contains("New.kt"))
    }

    fun `test a file created just before the call is added, not reported unchanged`() {
        File(root, "Fresh.kt").writeText("class Fresh\n")
        val result = call(
            MoveToChangelistTool(),
            """{"name":"Screen A","create_if_missing":true,"paths":["Fresh.kt"],"add_unversioned":true}"""
        )
        assertTrue(result.toString(), result.get("success").asBoolean)
        assertEquals(result.toString(), listOf("Fresh.kt"), result.getAsJsonArray("moved").strings())
    }

    fun `test move reports a failed VCS add as skipped, not moved`() {
        File(root, "New.kt").writeText("class New\n")
        val lock = File(root, ".git/index.lock")
        lock.writeText("")
        try {
            val result = call(
                MoveToChangelistTool(),
                """{"name":"Screen A","create_if_missing":true,"paths":["New.kt"],"add_unversioned":true}"""
            )
            assertTrue(result.toString(), result.get("success").asBoolean)
            assertTrue(result.toString(), result.getAsJsonArray("moved").isEmpty)
            val reason = result.getAsJsonObject("skipped").get("New.kt")?.asString.orEmpty()
            assertTrue(result.toString(), reason.startsWith("could not add to VCS"))
        } finally {
            lock.delete()
        }
    }

    fun `test move into a missing list fails without create_if_missing`() {
        edit("A.kt")
        val result = call(MoveToChangelistTool(), """{"name":"Nope","paths":["A.kt"]}""")
        assertFalse(result.get("success").asBoolean)
        assertTrue(result.error(), result.error().contains("not found"))
    }

    // ---- rename-changelist ----

    fun `test rename keeps the files`() {
        edit("A.kt")
        call(MoveToChangelistTool(), """{"name":"Screen A","create_if_missing":true,"paths":["A.kt"]}""")
        val result = call(RenameChangelistTool(), """{"name":"Screen A","new_name":"Screen A v2"}""")
        assertTrue(result.toString(), result.get("success").asBoolean)
        assertNull(clm.findChangeList("Screen A"))
        assertEquals(listOf("A.kt"), filesIn("Screen A v2"))
    }

    // ---- set-active-changelist ----

    fun `test set-active returns the previous list`() {
        val original = clm.defaultChangeList.name
        call(CreateChangelistTool(), """{"name":"Screen A"}""")
        val result = call(SetActiveChangelistTool(), """{"name":"Screen A"}""")
        assertTrue(result.toString(), result.get("success").asBoolean)
        assertEquals(original, result.get("previous").asString)
        assertEquals("Screen A", clm.defaultChangeList.name)
    }

    fun `test an edit made before switching stays in the old active list`() {
        val original = clm.defaultChangeList.name
        call(CreateChangelistTool(), """{"name":"Screen A"}""")
        edit("A.kt") // not yet seen by the IDE
        call(SetActiveChangelistTool(), """{"name":"Screen A"}""")
        edit("C.kt") // made while Screen A is active
        call(ListChangelistsTool(), "{}")
        assertEquals(listOf("A.kt"), filesIn(original))
        assertEquals(listOf("C.kt"), filesIn("Screen A"))
    }

    // ---- delete-changelist ----

    fun `test delete refuses the active list`() {
        val result = call(DeleteChangelistTool(), """{"name":"${clm.defaultChangeList.name}"}""")
        assertFalse(result.get("success").asBoolean)
        assertTrue(result.error(), result.error().contains("active changelist"))
    }

    fun `test delete needs move_to for a non-empty list, then moves the files back`() {
        val original = clm.defaultChangeList.name
        edit("A.kt")
        call(MoveToChangelistTool(), """{"name":"Screen A","create_if_missing":true,"paths":["A.kt"]}""")

        val refused = call(DeleteChangelistTool(), """{"name":"Screen A"}""")
        assertFalse(refused.get("success").asBoolean)
        assertTrue(refused.error(), refused.error().contains("move_to"))

        val deleted = call(DeleteChangelistTool(), """{"name":"Screen A","move_to":"$original"}""")
        assertTrue(deleted.toString(), deleted.get("success").asBoolean)
        assertEquals(1, deleted.get("movedFiles").asInt)
        assertNull(clm.findChangeList("Screen A"))
        assertEquals(listOf("A.kt"), filesIn(original))
        assertEquals("class A // edited\n", File(root, "A.kt").readText())
    }

    fun `test delete refuses a read-only list`() {
        call(CreateChangelistTool(), """{"name":"Owned"}""")
        assertTrue(clm.setReadOnly("Owned", true))
        val result = call(DeleteChangelistTool(), """{"name":"Owned"}""")
        assertFalse(result.get("success").asBoolean)
        assertTrue(result.error(), result.error().contains("read-only"))
        assertNotNull(clm.findChangeList("Owned"))
    }

    // ---- shared behaviour ----

    fun `test every tool fails clearly when changelists are turned off`() {
        Registry.get("vcs.disable.changelists").setValue(true, testRootDisposable)
        PlatformTestUtil.waitWhileBusy { clm.areChangeListsEnabled() }
        val calls = listOf(
            ListChangelistsTool() to "{}",
            CreateChangelistTool() to """{"name":"X"}""",
            SetActiveChangelistTool() to """{"name":"X"}""",
            MoveToChangelistTool() to """{"name":"X","paths":["A.kt"]}""",
            RenameChangelistTool() to """{"name":"X","new_name":"Y"}""",
            DeleteChangelistTool() to """{"name":"X"}"""
        )
        for ((tool, args) in calls) {
            val result = call(tool, args)
            assertFalse(tool.javaClass.simpleName, result.get("success").asBoolean)
            assertEquals(tool.javaClass.simpleName, CHANGELISTS_DISABLED_MESSAGE, result.error())
        }
    }

    // ---- helpers ----

    private fun call(tool: Tool, args: String): JsonObject {
        val json = JsonParser.parseString(args).asJsonObject
        return JsonParser.parseString(onPooledThread { tool.execute(json) }).asJsonObject
    }

    /** Runs [action] off the EDT, as the HTTP server does, while this (EDT) thread keeps dispatching. */
    private fun <T> onPooledThread(action: () -> T): T =
        PlatformTestUtil.waitForFuture(
            ApplicationManager.getApplication().executeOnPooledThread(Callable { action() }),
            TimeUnit.SECONDS.toMillis(60)
        )

    private fun refreshChanges() {
        VcsDirtyScopeManager.getInstance(project).markEverythingDirty()
        onPooledThread { assertTrue(awaitChangeListUpdate(clm, CHANGELIST_FULL_REFRESH_TIMEOUT_SECONDS)) }
    }

    private fun edit(name: String) {
        File(root, name).writeText("class ${name.removeSuffix(".kt")} // edited\n")
    }

    /** Files in a changelist as the IDE sees them now, after a full rescan. */
    private fun filesIn(listName: String): List<String> {
        onPooledThread { refreshFromDisk(project); awaitChangeListUpdate(clm, CHANGELIST_FULL_REFRESH_TIMEOUT_SECONDS) }
        val list = ChangeListManager.getInstance(project).findChangeList(listName)
            ?: throw AssertionError("no changelist '$listName'")
        return list.toInfo(project, includeFiles = true).files!!.map { it.path }
    }

    private fun git(vararg args: String): String {
        val process = ProcessBuilder(listOf("git") + args).directory(root).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(60, TimeUnit.SECONDS) && process.exitValue() == 0) { "git ${args.joinToString(" ")}: $output" }
        return output
    }

    private fun JsonObject.lists(): List<JsonObject> = getAsJsonArray("changelists").map { it.asJsonObject }
    private fun JsonObject.filePaths(): List<String> = getAsJsonArray("files").map { it.asJsonObject.get("path").asString }
    private fun JsonObject.error(): String = get("error")?.asString.orEmpty()
    private fun JsonArray.strings(): List<String> = map { it.asString }
}
