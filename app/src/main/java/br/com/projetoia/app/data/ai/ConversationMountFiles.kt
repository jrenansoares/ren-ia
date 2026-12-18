package br.com.projetoia.app.data.ai

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.io.File
import java.net.URI

/** Files a Linux process may see for one conversation: its own attachments and its own saved tool outputs. */
internal data class ConversationMountFiles(val uploads: List<File>, val toolOutputs: List<File>)

private val TOOL_OUTPUT_REFERENCE = Regex("/tool_outputs/([A-Za-z0-9-]{1,80}\\.txt)")

internal fun conversationMountFiles(
    history: List<UIMessage>,
    uploadDirectory: File,
    toolOutputDirectory: File,
): ConversationMountFiles {
    val uploadRoot = uploadDirectory.canonicalFile
    val outputRoot = toolOutputDirectory.canonicalFile
    val uploads = linkedSetOf<File>()
    val outputs = linkedSetOf<File>()

    fun upload(url: String) {
        val file = runCatching { File(URI(url)).canonicalFile }.getOrNull() ?: return
        if (file.parentFile == uploadRoot && file.isFile) uploads += file
    }

    fun text(value: String) {
        TOOL_OUTPUT_REFERENCE.findAll(value).forEach { match ->
            val file = File(outputRoot, match.groupValues[1]).canonicalFile
            if (file.parentFile == outputRoot && file.isFile) outputs += file
        }
    }

    fun visit(part: UIMessagePart) {
        when (part) {
            is UIMessagePart.Image -> upload(part.url)
            is UIMessagePart.Video -> upload(part.url)
            is UIMessagePart.Audio -> upload(part.url)
            is UIMessagePart.Document -> upload(part.url)
            is UIMessagePart.Text -> text(part.text)
            is UIMessagePart.Tool -> part.output.forEach(::visit)
            else -> Unit
        }
    }

    history.forEach { message -> message.parts.forEach(::visit) }
    return ConversationMountFiles(uploads.toList(), outputs.toList())
}
