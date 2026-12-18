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

/** OpenCode only reads inside the project, so the conversation's attachments are copied into it. */
class ProjectAttachmentsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val root = "anexos-test"

    private fun setup(): Triple<WorkspaceManager, File, File> {
        val upload = tempFolder.newFolder("upload")
        val manager = WorkspaceManager(
            baseDir = tempFolder.newFolder("workspaces"),
            bindMounts = listOf(WorkspaceBindMount(source = upload, target = "/upload", conversationScoped = true)),
        ).also { it.ensureWorkspace(root) }
        return Triple(manager, upload, manager.filesDir(root))
    }

    @Test
    fun copiesOnlyTheGivenAttachmentsIntoTheProject() {
        val (manager, upload, project) = setup()
        val mine = File(upload, "mine.png").apply { writeText("mine") }
        File(upload, "theirs.png").writeText("theirs")

        val staged = manager.stageProjectAttachments(root, "", listOf(mine))

        assertEquals("${WorkspaceManager.ROOTFS_WORKSPACE_DIR}/.ren-anexos", staged.rootfsDir)
        assertEquals(listOf("mine.png"), staged.names)
        assertEquals("mine", File(project, ".ren-anexos/mine.png").readText())
        assertFalse(File(project, ".ren-anexos/theirs.png").exists())
    }

    @Test
    fun editingTheProjectCopyNeverChangesTheOriginal() {
        val (manager, upload, project) = setup()
        val original = File(upload, "doc.txt").apply { writeText("original") }
        manager.stageProjectAttachments(root, "", listOf(original))

        File(project, ".ren-anexos/doc.txt").writeText("alterado pelo agente")

        assertEquals("original", original.readText())
    }

    @Test
    fun restagingRemovesAttachmentsOfAnotherConversation() {
        val (manager, upload, project) = setup()
        val first = File(upload, "a.txt").apply { writeText("a") }
        val second = File(upload, "b.txt").apply { writeText("b") }

        manager.stageProjectAttachments(root, "", listOf(first))
        manager.stageProjectAttachments(root, "", listOf(second))

        assertFalse(File(project, ".ren-anexos/a.txt").exists())
        assertTrue(File(project, ".ren-anexos/b.txt").exists())
        manager.stageProjectAttachments(root, "", emptyList())
        assertFalse(File(project, ".ren-anexos").exists())
    }

    @Test
    fun plantedSymlinksAreRemovedNotFollowed() {
        val (manager, upload, project) = setup()
        val victimDir = tempFolder.newFolder("victim")
        val victim = File(victimDir, "keep.txt").apply { writeText("keep") }
        File(project, ".ren-anexos").mkdirs()
        Files.createSymbolicLink(File(project, ".ren-anexos/escape").toPath(), victimDir.toPath())

        manager.stageProjectAttachments(root, "", listOf(File(upload, "x.txt").apply { writeText("x") }))

        assertTrue(victim.exists())
        assertFalse(Files.exists(File(project, ".ren-anexos/escape").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun aSymlinkedAttachmentFolderIsReplacedNotFollowed() {
        val (manager, upload, project) = setup()
        val victimDir = tempFolder.newFolder("victim2")
        File(victimDir, "keep.txt").writeText("keep")
        Files.createSymbolicLink(File(project, ".ren-anexos").toPath(), victimDir.toPath())

        manager.stageProjectAttachments(root, "", listOf(File(upload, "x.txt").apply { writeText("x") }))

        assertTrue(File(victimDir, "keep.txt").exists())
        assertFalse(File(victimDir, "x.txt").exists())
        assertFalse(Files.isSymbolicLink(File(project, ".ren-anexos").toPath()))
    }

    @Test
    fun workingDirectoryCannotEscapeTheProject() {
        val (manager, upload, _) = setup()
        val file = File(upload, "x.txt").apply { writeText("x") }
        assertThrows(IllegalArgumentException::class.java) {
            manager.stageProjectAttachments(root, "../..", listOf(file))
        }
    }

    @Test
    fun attachmentsStayOutOfTheUsersGitRepository() {
        val (manager, upload, project) = setup()
        File(project, "app/.git/info").mkdirs()
        val file = File(upload, "x.txt").apply { writeText("x") }

        manager.stageProjectAttachments(root, "app", listOf(file))
        manager.stageProjectAttachments(root, "app", listOf(file))

        val exclude = File(project, "app/.git/info/exclude").readLines()
        assertEquals(1, exclude.count { it == "/.ren-anexos/" })
        assertTrue(File(project, "app/.ren-anexos/x.txt").exists())
    }

    @Test
    fun oversizedAttachmentsAreListedAsSkipped() {
        val (manager, upload, project) = setup()
        val big = File(upload, "big.bin").apply { writeBytes(ByteArray(2048)) }

        val staged = manager.stageProjectAttachments(root, "", listOf(big), maxBytes = 1024)

        assertEquals(emptyList<String>(), staged.names)
        assertEquals(listOf("big.bin"), staged.skipped)
        assertFalse(File(project, ".ren-anexos/big.bin").exists())
    }
}
