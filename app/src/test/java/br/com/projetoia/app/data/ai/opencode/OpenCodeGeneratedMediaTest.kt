package br.com.projetoia.app.data.ai.opencode

import br.com.projetoia.app.data.ai.transformers.DocumentAsPromptTransformer
import br.com.projetoia.app.utils.isAllowedFileType
import br.com.projetoia.app.utils.isBinaryOrArchiveAttachment
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class OpenCodeGeneratedMediaTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `collects newly generated images and audio while ignoring existing files and ren-anexos`() {
        val project = temp.newFolder("project")
        val uploadDir = temp.newFolder("upload")

        val oldImg = File(project, "old.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val stagedDir = File(project, ".ren-anexos").apply { mkdirs() }
        File(stagedDir, "incoming.png").writeBytes(byteArrayOf(4, 5, 6))

        val before = OpenCodeGeneratedMedia.snapshotProjectMedia(project)

        val newImg = File(project, "charts/plot.png").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
        }
        val newAudio = File(project, "out/melody.wav").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(0x52, 0x49, 0x46, 0x46))
        }
        File(project, "notes.txt").writeText("ignored text")

        val parts = OpenCodeGeneratedMedia.collectGeneratedMediaParts(project, before, uploadDir)
        assertEquals(2, parts.size)
        assertEquals(1, parts.filterIsInstance<UIMessagePart.Image>().size)
        assertEquals(1, parts.filterIsInstance<UIMessagePart.Audio>().size)
        assertTrue(uploadDir.listFiles().orEmpty().any { it.name.endsWith("_plot.png") })
        assertTrue(uploadDir.listFiles().orEmpty().any { it.name.endsWith("_melody.wav") })
        assertTrue(oldImg.exists() && newImg.exists() && newAudio.exists())
    }

    @Test
    fun `skips files above maxBytes and ignores git directory`() {
        val project = temp.newFolder("project2")
        val uploadDir = temp.newFolder("upload2")
        val before = OpenCodeGeneratedMedia.snapshotProjectMedia(project)

        File(project, ".git").apply { mkdirs(); File(this, "icon.png").writeBytes(byteArrayOf(1, 2)) }
        File(project, "huge.png").writeBytes(ByteArray(2048))

        val parts = OpenCodeGeneratedMedia.collectGeneratedMediaParts(project, before, uploadDir, maxBytes = 1024)
        assertTrue(parts.isEmpty())
    }

    @Test
    fun `allows archives executables and pdf while classifying binary attachments safely`() {
        assertTrue(isAllowedFileType("projeto.zip", "application/zip"))
        assertTrue(isAllowedFileType("pacote.7z", "application/octet-stream"))
        assertTrue(isAllowedFileType("app.exe", "application/x-msdownload"))
        assertTrue(isAllowedFileType("relatorio.pdf", "application/pdf"))
        assertTrue(isBinaryOrArchiveAttachment("projeto.zip", "application/zip"))
        assertTrue(isBinaryOrArchiveAttachment("app.exe", "application/octet-stream"))
        assertFalse(isBinaryOrArchiveAttachment("Main.kt", "text/plain"))
    }

    @Test
    fun `zip summary lists archive entries without dumping raw binary bytes`() {
        val zipFile = File(temp.root, "bundle.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            zos.putNextEntry(ZipEntry("src/main.py"))
            zos.write("print('hi')".toByteArray())
            zos.closeEntry()
        }
        val doc = UIMessagePart.Document(zipFile.toURI().toString(), "bundle.zip", "application/zip")
        val summary = DocumentAsPromptTransformer.summarizeBinaryOrArchive(zipFile, doc)
        assertTrue(summary.contains("bundle.zip"))
        assertTrue(summary.contains("src/main.py"))

        val exeFile = File(temp.root, "tool.exe").apply { writeBytes(byteArrayOf(0x4D, 0x5A, 0x00, 0x01)) }
        val exeDoc = UIMessagePart.Document(exeFile.toURI().toString(), "tool.exe", "application/x-msdownload")
        val exeSummary = DocumentAsPromptTransformer.summarizeBinaryOrArchive(exeFile, exeDoc)
        assertTrue(exeSummary.contains("tool.exe"))
        assertTrue(exeSummary.contains("sem executar automaticamente"))
    }
}
