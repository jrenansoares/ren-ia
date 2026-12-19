package br.com.projetoia.app.data.ai.transformers

import androidx.core.net.toFile
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import br.com.projetoia.app.utils.isBinaryOrArchiveAttachment
import me.rerere.document.DocxParser
import me.rerere.document.EpubParser
import me.rerere.document.PdfParser
import me.rerere.document.PptxParser
import java.io.File
import java.util.Locale
import java.util.zip.ZipFile

object DocumentAsPromptTransformer : InputMessageTransformer {
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return withContext(Dispatchers.IO) {
            messages.map { message ->
                message.copy(
                    parts = message.parts.toMutableList().apply {
                        val documents = filterIsInstance<UIMessagePart.Document>()
                        if (documents.isNotEmpty()) {
                            documents.forEach { document ->
                                val content = readDocumentContent(document)
                                val path = resolveWorkspacePath(document)
                                val pathAttr = path?.let { " path=\"$it\"" } ?: ""
                                val prompt = """
                                  <UploadFile name="${document.fileName}"$pathAttr>
                                  ```
                                  $content
                                  ```
                                  </UploadFile>
                                  """.trimMargin()
                                add(0, UIMessagePart.Text(prompt))
                            }
                        }
                    }
                )
            }
        }
    }

    private fun parsePdfAsText(file: File): String {
        return PdfParser.parserPdf(file)
    }

    private fun parseDocxAsText(file: File): String {
        return DocxParser.parse(file)
    }

    private fun parsePptxAsText(file: File): String {
        return PptxParser.parse(file)
    }

    private fun parseEpubAsText(file: File): String {
        return EpubParser.parse(file)
    }

    // 上传文件保存在 filesDir/upload 下, 该目录通过 proot 挂载到 workspace 的 /upload
    // 返回文件在 workspace 内的绝对路径, 便于 AI 用 workspace 工具直接读取原始文件
    private fun resolveWorkspacePath(document: UIMessagePart.Document): String? {
        val file = runCatching { document.url.toUri().toFile() }.getOrNull() ?: return null
        if (file.parentFile?.name != "upload") return null
        return "/upload/${file.name}"
    }

    private fun readDocumentContent(document: UIMessagePart.Document): String {
        val file = runCatching { document.url.toUri().toFile() }.getOrNull()
            ?: return "[ERROR, invalid file uri: ${document.fileName}]"
        if (!file.exists() || !file.isFile) {
            return "[ERROR, file not found: ${document.fileName}]"
        }
        return runCatching {
            when {
                document.mime == "application/pdf" -> parsePdfAsText(file)
                document.mime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> parseDocxAsText(file)
                document.mime == "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> parsePptxAsText(file)
                document.mime == "application/epub+zip" -> parseEpubAsText(file)
                isBinaryOrArchiveAttachment(document.fileName, document.mime) -> summarizeBinaryOrArchive(file, document)
                else -> file.readText()
            }
        }.getOrElse {
            "[ERROR, failed to read file: ${document.fileName}]"
        }
    }

    internal fun summarizeBinaryOrArchive(file: File, document: UIMessagePart.Document): String {
        val ext = document.fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val sizeBytes = file.length()
        if (ext == "zip" || ext == "apk" || document.mime.equals("application/zip", ignoreCase = true) ||
            document.mime.equals("application/x-zip-compressed", ignoreCase = true)
        ) {
            val listing = runCatching {
                ZipFile(file).use { zip ->
                    val names = mutableListOf<String>()
                    var total = 0
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        total++
                        if (names.size < 40) names += entry.name
                    }
                    total to names
                }
            }.getOrNull()
            if (listing != null) {
                val (total, names) = listing
                return buildString {
                    appendLine("[Arquivo compactado: ${document.fileName} (${sizeBytes} bytes, $total entradas). Não extraído automaticamente.]")
                    names.forEach { appendLine("- $it") }
                    if (total > names.size) appendLine("... (+${total - names.size} entradas)")
                }.trimEnd()
            }
        }
        return "[Arquivo binário/compactado: ${document.fileName}, tipo=${document.mime}, tamanho=${sizeBytes} bytes. Conteúdo bruto omitido do prompt; inspecione com ferramentas apropriadas sem executar automaticamente.]"
    }
}
