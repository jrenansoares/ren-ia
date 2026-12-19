package br.com.projetoia.app.utils

import android.content.Context
import android.net.Uri
import android.util.Log
import me.rerere.ai.ui.UIMessage
import br.com.projetoia.app.Screen
import br.com.projetoia.app.ui.context.Navigator
import kotlin.uuid.Uuid

private const val TAG = "ChatUtil"

fun navigateToChatPage(
    navigator: Navigator,
    chatId: Uuid = Uuid.random(),
    initText: String? = null,
    initFiles: List<Uri> = emptyList(),
    nodeId: Uuid? = null,
) {
    Log.i(TAG, "navigateToChatPage: navigate to $chatId")
    navigator.clearAndNavigate(
        Screen.Chat(
            id = chatId.toString(),
            text = initText,
            files = initFiles.map { it.toString() },
            nodeId = nodeId?.toString(),
        )
    )
}

fun Context.copyMessageToClipboard(message: UIMessage) {
    this.writeClipboardText(message.toText())
}

private val ALLOWED_MIME_TYPES = setOf(
    "text/plain", "text/html", "text/css", "text/javascript", "text/csv", "text/xml",
    "application/json", "application/javascript", "application/pdf",
    "application/msword",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.ms-excel",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "application/vnd.ms-powerpoint",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "application/epub+zip",
    "application/zip",
    "application/x-zip-compressed",
    "application/gzip",
    "application/x-gzip",
    "application/x-tar",
    "application/x-7z-compressed",
    "application/vnd.rar",
    "application/x-rar-compressed",
    "application/x-bzip2",
    "application/x-xz",
    "application/x-msdownload",
    "application/vnd.microsoft.portable-executable",
    "application/vnd.android.package-archive",
)

private val ARCHIVE_EXTENSIONS = setOf(
    "zip", "tar", "gz", "tgz", "7z", "rar", "bz2", "xz",
)

private val BINARY_ATTACHMENT_EXTENSIONS = setOf(
    "exe", "apk", "dll", "so", "bin", "elf", "msi", "deb", "rpm",
)

private val ALLOWED_FILE_EXTENSIONS = setOf(
    "txt", "md", "csv", "json", "js", "jsx", "mjs", "cjs",
    "html", "css", "vue", "svelte", "xml", "agc", "pdf",
    "py", "rb", "lua", "sql", "java", "kt", "ts", "tsx",
    "dart", "php", "swift", "go",
    "bat", "cmd", "ps1", "psm1", "sh", "bash", "zsh", "fish",
    "c", "h", "cpp", "cc", "cxx", "hpp", "hh", "hxx",
    "rs", "cs", "markdown", "mdx",
    "toml", "ini", "env", "gradle", "kts", "properties",
    "proto", "graphql", "gql", "yml", "yaml",
) + ARCHIVE_EXTENSIONS + BINARY_ATTACHMENT_EXTENSIONS

fun isBinaryOrArchiveAttachment(fileName: String, mime: String): Boolean {
    val extension = fileName.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
    if (extension in ARCHIVE_EXTENSIONS || extension in BINARY_ATTACHMENT_EXTENSIONS) return true
    val lowerMime = mime.lowercase(java.util.Locale.ROOT)
    return lowerMime in setOf(
        "application/zip",
        "application/x-zip-compressed",
        "application/gzip",
        "application/x-gzip",
        "application/x-tar",
        "application/x-7z-compressed",
        "application/vnd.rar",
        "application/x-rar-compressed",
        "application/x-bzip2",
        "application/x-xz",
        "application/x-msdownload",
        "application/vnd.microsoft.portable-executable",
        "application/vnd.android.package-archive",
        "application/octet-stream",
    )
}

fun isAllowedFileType(fileName: String, mime: String): Boolean {
    val lowerMime = mime.lowercase(java.util.Locale.ROOT)
    if (lowerMime in ALLOWED_MIME_TYPES || lowerMime.startsWith("text/")) return true
    val extension = fileName.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
    return extension in ALLOWED_FILE_EXTENSIONS
}
