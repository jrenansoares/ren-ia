package br.com.projetoia.app.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ConversationMountFilesTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `collects only attachments and tool outputs referenced by this conversation`() {
        val upload = temp.newFolder("upload")
        val outputs = temp.newFolder("tool_outputs")
        val image = File(upload, "img.png").apply { writeText("x") }
        val doc = File(upload, "doc.pdf").apply { writeText("x") }
        File(upload, "other.pdf").writeText("other conversation")
        val saved = File(outputs, "1b2c3d4e-0000-4000-8000-000000000001.txt").apply { writeText("long output") }
        File(outputs, "1b2c3d4e-0000-4000-8000-000000000002.txt").writeText("other conversation")
        val outside = temp.newFile("outside.txt")

        val history = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Image(url = image.toURI().toString()),
                    UIMessagePart.Document(url = doc.toURI().toString(), fileName = "doc.pdf"),
                    UIMessagePart.Document(url = outside.toURI().toString(), fileName = "outside.txt"),
                ),
            ),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "1",
                        toolName = "workspace_shell",
                        input = "{}",
                        output = listOf(UIMessagePart.Text("Full output saved to: /tool_outputs/${saved.name}")),
                    ),
                    UIMessagePart.Text("see /tool_outputs/../../secret.txt and /tool_outputs/missing.txt"),
                ),
            ),
        )

        val files = conversationMountFiles(history, upload, outputs)

        assertEquals(setOf(image.canonicalFile, doc.canonicalFile), files.uploads.toSet())
        assertEquals(listOf(saved.canonicalFile), files.toolOutputs)
    }
}
