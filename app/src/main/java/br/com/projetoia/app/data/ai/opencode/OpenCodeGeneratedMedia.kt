package br.com.projetoia.app.data.ai.opencode

import me.rerere.ai.ui.UIMessagePart
import java.io.File
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.EnumSet
import java.util.Locale
import kotlin.uuid.Uuid

internal data class MediaFileStamp(val modifiedMillis: Long, val sizeBytes: Long)

/**
 * Detects images and audio files newly created or updated inside a project during an OpenCode turn
 * and copies them safely into the app's upload directory so the chat UI can preview images and play audio.
 * Never follows symlinks and never scans `.git` or `.ren-anexos`.
 */
internal object OpenCodeGeneratedMedia {
    private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif")
    private val AUDIO_EXTENSIONS = setOf("mp3", "wav", "ogg", "m4a", "flac", "aac", "opus")
    private val IGNORED_DIRS = setOf(".git", ".ren-anexos", "node_modules", ".venv", "__pycache__", ".gradle", "build", "dist")

    private const val MAX_SCAN_DEPTH = 6
    private const val MAX_MEDIA_FILES_PER_TURN = 8
    private const val MAX_MEDIA_BYTES = 50L * 1024 * 1024

    fun snapshotProjectMedia(projectDir: File): Map<String, MediaFileStamp> {
        val root = runCatching { projectDir.canonicalFile }.getOrNull() ?: return emptyMap()
        if (!root.isDirectory) return emptyMap()
        val rootPath = root.toPath()
        val found = LinkedHashMap<String, MediaFileStamp>()
        runCatching {
            Files.walkFileTree(
                rootPath,
                EnumSet.noneOf(FileVisitOption::class.java),
                MAX_SCAN_DEPTH,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (dir != rootPath) {
                            if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                            val name = dir.fileName?.toString().orEmpty()
                            if (name in IGNORED_DIRS) return FileVisitResult.SKIP_SUBTREE
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (!attrs.isRegularFile || attrs.isSymbolicLink) return FileVisitResult.CONTINUE
                        val ext = file.fileName?.toString()?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
                        if (ext in IMAGE_EXTENSIONS || ext in AUDIO_EXTENSIONS) {
                            val rel = rootPath.relativize(file).toString().replace(File.separatorChar, '/')
                            found[rel] = MediaFileStamp(
                                modifiedMillis = attrs.lastModifiedTime().toMillis(),
                                sizeBytes = attrs.size(),
                            )
                        }
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }
        return found
    }

    fun collectGeneratedMediaParts(
        projectDir: File,
        before: Map<String, MediaFileStamp>,
        uploadDir: File,
        maxFiles: Int = MAX_MEDIA_FILES_PER_TURN,
        maxBytes: Long = MAX_MEDIA_BYTES,
    ): List<UIMessagePart> {
        val root = runCatching { projectDir.canonicalFile }.getOrNull() ?: return emptyList()
        if (!root.isDirectory) return emptyList()
        val after = snapshotProjectMedia(root)
        val changed = after.entries
            .filter { (rel, stamp) ->
                val prev = before[rel]
                stamp.sizeBytes in 1..maxBytes && (prev == null || prev != stamp)
            }
            .sortedByDescending { it.value.modifiedMillis }
            .take(maxFiles)

        if (changed.isEmpty()) return emptyList()
        uploadDir.mkdirs()

        val parts = mutableListOf<UIMessagePart>()
        for ((rel, _) in changed) {
            val source = File(root, rel)
            val sourcePath = source.toPath()
            if (Files.isSymbolicLink(sourcePath) || !Files.isRegularFile(sourcePath, LinkOption.NOFOLLOW_LINKS)) {
                continue
            }
            val canonical = runCatching { source.canonicalFile }.getOrNull() ?: continue
            if (canonical.path != root.path && !canonical.path.startsWith(root.path + File.separator)) continue

            val ext = canonical.extension.lowercase(Locale.ROOT)
            val cleanBase = canonical.nameWithoutExtension
                .replace(Regex("[^A-Za-z0-9._-]"), "_")
                .take(48)
                .ifBlank { "media" }
            val target = File(uploadDir, "opencode_${Uuid.random()}_$cleanBase.$ext")
            val copied = runCatching {
                Files.copy(canonical.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                target
            }.getOrNull() ?: continue
            val uri = copied.toURI().toString()
            when (ext) {
                in IMAGE_EXTENSIONS -> parts += UIMessagePart.Image(uri)
                in AUDIO_EXTENSIONS -> parts += UIMessagePart.Audio(uri)
            }
        }
        return parts
    }
}
