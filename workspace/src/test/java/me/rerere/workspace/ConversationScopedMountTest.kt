package me.rerere.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Linux processes must only see the attachments and tool outputs of the conversation being run. */
class ConversationScopedMountTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val root = "scoped-test"

    private fun manager(upload: File): WorkspaceManager = WorkspaceManager(
        baseDir = tempFolder.newFolder("workspaces"),
        bindMounts = listOf(WorkspaceBindMount(source = upload, target = "/upload", conversationScoped = true)),
    ).also { it.ensureWorkspace(root) }

    @Test
    fun scopedMountDoesNotExposeTheGlobalFolder() {
        val upload = tempFolder.newFolder("upload")
        File(upload, "other-conversation.pdf").writeText("private")
        val manager = manager(upload)

        val location = manager.resolveRootfsPath(root, "/upload/other-conversation.pdf")

        assertNotEquals(upload.canonicalFile, location.rootDir.canonicalFile)
        assertFalse(File(location.rootDir, "other-conversation.pdf").exists())
    }

    @Test
    fun stagingExposesOnlyTheGivenFiles() {
        val upload = tempFolder.newFolder("upload")
        val mine = File(upload, "mine.txt").apply { writeText("mine") }
        File(upload, "theirs.txt").writeText("theirs")
        val manager = manager(upload)

        manager.stageConversationFiles(root, "/upload", listOf(mine))

        val view = manager.resolveRootfsPath(root, "/upload/mine.txt").rootDir
        assertEquals("mine", File(view, "mine.txt").readText())
        assertFalse(File(view, "theirs.txt").exists())
    }

    @Test
    fun restagingRemovesFilesOfThePreviousConversation() {
        val upload = tempFolder.newFolder("upload")
        val first = File(upload, "first.txt").apply { writeText("1") }
        val second = File(upload, "second.txt").apply { writeText("2") }
        val manager = manager(upload)

        manager.stageConversationFiles(root, "/upload", listOf(first))
        manager.stageConversationFiles(root, "/upload", listOf(second))

        val view = manager.resolveRootfsPath(root, "/upload/second.txt").rootDir
        assertFalse(File(view, "first.txt").exists())
        assertTrue(File(view, "second.txt").exists())
        assertTrue("original attachment must survive", first.exists())
    }

    @Test
    fun filesOutsideTheMountSourceAreRejected() {
        val upload = tempFolder.newFolder("upload")
        val outside = tempFolder.newFile("secret.txt")
        val manager = manager(upload)

        assertThrows(IllegalArgumentException::class.java) {
            manager.stageConversationFiles(root, "/upload", listOf(outside))
        }
    }

    @Test
    fun clearingTheViewDoesNotFollowSymlinksCreatedInsideIt() {
        val upload = tempFolder.newFolder("upload")
        val victimDir = tempFolder.newFolder("victim")
        val victim = File(victimDir, "keep.txt").apply { writeText("keep") }
        val manager = manager(upload)
        manager.stageConversationFiles(root, "/upload", emptyList())
        val view = manager.resolveRootfsPath(root, "/upload").rootDir
        // A process inside PRoot can write into the view and plant a link to app data.
        Files.createSymbolicLink(File(view, "escape").toPath(), victimDir.toPath())

        manager.stageConversationFiles(root, "/upload", emptyList())

        assertTrue(victim.exists())
        assertFalse(Files.exists(File(view, "escape").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun addingAFileDuringATurnKeepsTheStagedOnes() {
        val upload = tempFolder.newFolder("upload")
        val staged = File(upload, "a.txt").apply { writeText("a") }
        val created = File(upload, "b.txt").apply { writeText("b") }
        val manager = manager(upload)

        manager.stageConversationFiles(root, "/upload", listOf(staged))
        manager.addConversationFile(root, "/upload", created)

        val view = manager.resolveRootfsPath(root, "/upload/a.txt").rootDir
        assertTrue(File(view, "a.txt").exists())
        assertTrue(File(view, "b.txt").exists())
    }
}
