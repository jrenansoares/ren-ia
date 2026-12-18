package me.rerere.workspace

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class WorkspaceManager(
    private val baseDir: File,
    private val config: WorkspaceConfig = WorkspaceConfig(),
    private val shellRunner: WorkspaceShellRunner = HostShellRunner(),
    private val bindMounts: List<WorkspaceBindMount> = emptyList(),
) {
    private val fileSystem = WorkspaceFileSystem(config)

    val layout = WorkspaceLayout(
        workspaceDir = ROOTFS_WORKSPACE_DIR,
        writableRoots = listOf(ROOTFS_WORKSPACE_DIR, "/tmp") +
            bindMounts.filter { it.writable }.map { it.target.trimEnd('/') },
    )

    init {
        baseDir.mkdirs()
        restoreRootfsIfNeeded(sharedLinuxDir())
    }

    fun backend(root: String, shellCompatibilityMode: Boolean = false): WorkspaceBackend =
        LocalWorkspaceBackend(this, root, shellCompatibilityMode)

    fun ensureWorkspace(root: String): File {
        val dir = workspaceDir(root)
        restoreRootfsIfNeeded(privateLinuxDir(root))
        filesDir(root).mkdirs()
        tempDir(root).mkdirs()
        if (usesSharedLinux(root)) {
            homeDir(root).mkdirs()
            File(tempDir(root), "linux-tmp").mkdirs()
            File(tempDir(root), "linux-var-tmp").mkdirs()
        }
        return dir
    }

    fun workspaceDir(root: String): File {
        requireValidRoot(root)
        return File(baseDir, root)
    }

    fun filesDir(root: String): File = File(workspaceDir(root), FILES_DIR)

    /** Legacy/custom installations stay available until the project explicitly adopts the shared runtime. */
    fun privateLinuxDir(root: String): File = File(workspaceDir(root), LINUX_DIR)

    fun sharedLinuxDir(): File = File(File(baseDir, SHARED_RUNTIME_DIR), LINUX_DIR)

    fun sharedTempDir(): File = File(File(baseDir, SHARED_RUNTIME_DIR), TEMP_DIR)

    fun homeDir(root: String): File = File(workspaceDir(root), "home")

    private fun restoreRootfsIfNeeded(target: File) {
        val previous = File(target.parentFile, ".linux-previous")
        if (!target.exists() && previous.isDirectory) {
            check(
                previous.renameTo(target) || target.isDirectory
            ) { "Unable to recover the previous Linux installation" }
        }
    }

    fun usesSharedLinux(root: String): Boolean {
        val private = privateLinuxDir(root)
        val recovering = File(private.parentFile, ".linux-previous")
        return File(workspaceDir(root), SHARED_MARKER).isFile ||
            (private.list().isNullOrEmpty() && recovering.list().isNullOrEmpty())
    }

    fun linuxDir(root: String): File = if (usesSharedLinux(root)) sharedLinuxDir() else privateLinuxDir(root)

    fun hasSharedRootfs(): Boolean = isUsableRootfs(sharedLinuxDir())

    fun useSharedLinux(root: String) {
        check(hasSharedRootfs()) { "Prepare the shared Linux environment first" }
        ensureWorkspace(root)
        File(workspaceDir(root), SHARED_MARKER).writeText("shared\n")
        ensureWorkspace(root)
    }

    fun usePrivateLinux(root: String) {
        File(workspaceDir(root), SHARED_MARKER).let { marker ->
            check(!marker.exists() || marker.delete()) { "Unable to select the project Linux environment" }
        }
    }

    private fun runtimeBindMounts(root: String): List<WorkspaceBindMount> {
        val mounts = if (!usesSharedLinux(root)) {
            bindMounts
        } else {
            listOf(
                WorkspaceBindMount(homeDir(root), ROOTFS_HOME_DIR),
                WorkspaceBindMount(File(tempDir(root), "linux-tmp"), "/tmp", writable = true),
                WorkspaceBindMount(File(tempDir(root), "linux-var-tmp"), "/var/tmp"),
            ) + bindMounts.filterNot { it.target.trimEnd('/') in setOf(ROOTFS_HOME_DIR, "/tmp", "/var/tmp") }
        }
        // Applies to private and shared Linux alike: never the global folder of a conversation-scoped mount.
        return mounts.map { mount ->
            if (mount.conversationScoped) mount.copy(source = conversationViewDir(root, mount.target)) else mount
        }
    }

    /** Per-project directory mounted in place of a conversation-scoped folder. */
    fun conversationViewDir(root: String, target: String): File =
        File(tempDir(root), "conversation-view/" + target.trim('/').replace('/', '_'))

    /** Replaces the view of [target] with exactly [files], which must be direct children of the mount source. */
    @Synchronized
    fun stageConversationFiles(root: String, target: String, files: Collection<File>) {
        val mount = scopedMount(target)
        val view = conversationViewDir(root, target)
        val sources = files.map { requireScopedSource(mount, it) }
        clearViewWithoutFollowingLinks(view)
        Files.createDirectories(view.toPath())
        sources.forEach { linkIntoView(view, it) }
    }

    /** Adds one file created during the current turn (ex.: a saved tool output) to the view of [target]. */
    @Synchronized
    fun addConversationFile(root: String, target: String, file: File) {
        val source = requireScopedSource(scopedMount(target), file)
        val view = conversationViewDir(root, target)
        Files.createDirectories(view.toPath())
        linkIntoView(view, source)
    }

    /**
     * Copies the attachments of the conversation being run into `<cwd>/.ren-anexos` for agents that may only read
     * inside the project (OpenCode denies external directories). Copies, never links: an approved edit of the copy
     * cannot change the user's original. Previous content is removed without following symlinks.
     */
    @Synchronized
    fun stageProjectAttachments(
        root: String,
        cwd: String,
        files: Collection<File>,
        maxBytes: Long = MAX_PROJECT_ATTACHMENT_BYTES,
    ): ProjectAttachments {
        val project = filesDir(root).canonicalFile
        val base = File(project, cwd.trim('/')).canonicalFile
        require(base == project || base.path.startsWith(project.path + File.separator)) {
            "Working directory is outside the project"
        }
        val sources = files.map { requireScopedSource(scopedMount("/upload"), it) }.distinct()
        val dir = File(base, PROJECT_ATTACHMENTS_DIR)
        clearViewWithoutFollowingLinks(dir)
        if (Files.isDirectory(dir.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) Files.delete(dir.toPath())
        val relative = base.relativeTo(project).invariantSeparatorsPath
        val rootfsDir = ROOTFS_WORKSPACE_DIR + (if (relative.isEmpty()) "" else "/$relative") + "/$PROJECT_ATTACHMENTS_DIR"
        if (sources.isEmpty()) return ProjectAttachments(rootfsDir, emptyList(), emptyList())

        Files.createDirectories(dir.toPath())
        val names = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        sources.forEach { source ->
            if (source.length() > maxBytes) {
                skipped += source.name
            } else {
                Files.copy(source.toPath(), File(dir, source.name).toPath())
                names += source.name
            }
        }
        excludeFromGit(base)
        return ProjectAttachments(rootfsDir, names, skipped)
    }

    /** Keeps the copies out of the user's repository without touching tracked files (.git/info/exclude is local). */
    private fun excludeFromGit(base: File) {
        val nofollow = java.nio.file.LinkOption.NOFOLLOW_LINKS
        val git = File(base, ".git")
        if (!Files.isDirectory(git.toPath(), nofollow)) return
        val info = File(git, "info")
        if (Files.isSymbolicLink(info.toPath())) return
        Files.createDirectories(info.toPath())
        val exclude = File(info, "exclude")
        if (Files.isSymbolicLink(exclude.toPath())) return
        val entry = "/$PROJECT_ATTACHMENTS_DIR/"
        val current = if (exclude.isFile) exclude.readText() else ""
        if (current.lines().any { it.trim() == entry }) return
        exclude.appendText((if (current.isNotEmpty() && !current.endsWith("\n")) "\n" else "") + entry + "\n")
    }

    private fun scopedMount(target: String): WorkspaceBindMount =
        bindMounts.singleOrNull { it.conversationScoped && it.target.trimEnd('/') == target.trimEnd('/') }
            ?: throw IllegalArgumentException("No conversation-scoped mount at $target")

    private fun requireScopedSource(mount: WorkspaceBindMount, file: File): File {
        val source = file.canonicalFile
        require(source.parentFile == mount.source.canonicalFile && source.isFile) {
            "File is not a direct child of the scoped mount source"
        }
        return source
    }

    private fun linkIntoView(view: File, source: File) {
        val link = File(view, source.name).toPath()
        if (Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        try {
            // Hard link: no extra space, and the view never points back into app storage by path.
            Files.createLink(link, source.toPath())
        } catch (e: Exception) {
            if (e is InterruptedException) throw e
            Files.copy(source.toPath(), link)
        }
    }

    /** Linux processes can write into the view, so symlinks there must be removed, never followed. */
    private fun clearViewWithoutFollowingLinks(view: File) {
        val path = view.toPath()
        if (!Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            Files.delete(path)
            return
        }
        Files.walkFileTree(path, object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
            override fun visitFile(
                file: java.nio.file.Path,
                attrs: java.nio.file.attribute.BasicFileAttributes,
            ): java.nio.file.FileVisitResult {
                Files.delete(file)
                return java.nio.file.FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(
                dir: java.nio.file.Path,
                exc: java.io.IOException?,
            ): java.nio.file.FileVisitResult {
                if (exc != null) throw exc
                if (dir != path) Files.delete(dir)
                return java.nio.file.FileVisitResult.CONTINUE
            }
        })
    }

    fun tempDir(root: String): File = File(workspaceDir(root), TEMP_DIR)

    fun hasRootfs(root: String): Boolean = isUsableRootfs(linuxDir(root))

    fun rootfsShell(root: String): String = rootfsShell(linuxDir(root))

    fun deleteWorkspace(root: String): Boolean = workspaceDir(root).deleteRecursively()

    fun listFiles(
        root: String,
        path: String = "",
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): List<WorkspaceFileEntry> =
        fileSystem.list(areaDir(root, area), path)

    fun readText(
        root: String,
        path: String,
        charset: Charset = StandardCharsets.UTF_8,
    ): String = fileSystem.readText(filesDir(root), path, charset)

    fun writeText(
        root: String,
        path: String,
        text: String,
        overwrite: Boolean = true,
        charset: Charset = StandardCharsets.UTF_8,
    ): WorkspaceFileEntry = fileSystem.writeText(filesDir(root), path, text, overwrite, charset)

    fun importFile(
        root: String,
        destinationPath: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
        fileName: String,
        inputStream: InputStream,
    ): WorkspaceFileEntry {
        val areaRoot = areaDir(root, area)
        val targetPath = if (destinationPath.isBlank()) fileName else "$destinationPath/$fileName"
        return fileSystem.importBytes(areaRoot, targetPath, inputStream)
    }

    fun fileSize(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): Long {
        val file = fileSystem.resolve(areaDir(root, area), path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        return file.length()
    }

    fun resolveFile(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): File {
        val file = fileSystem.resolve(areaDir(root, area), path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        return file
    }

    fun exportFile(
        root: String,
        path: String,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
        outputStream: OutputStream,
    ) {
        val file = fileSystem.resolve(areaDir(root, area), path)
        require(file.exists()) { "File does not exist: $path" }
        require(file.isFile) { "Path is not a file: $path" }
        outputStream.use { out -> file.inputStream().use { it.copyTo(out) } }
    }

    /**
     * 把 Rootfs 内的绝对路径映射到宿主机上的真实文件。
     *
     * bind mount 的 source 本身就是 Android 侧的普通目录, 因此 /skills 这类挂载路径
     * 可以直接用文件 IO 访问, 无需经过 PRoot; 只是 Rootfs 目录里对应位置是个空挂载点,
     * 按 [WorkspaceStorageArea.LINUX] 解析必然落空。
     */
    fun resolveRootfsPath(root: String, path: String): RootfsLocation {
        val trimmed = path.trim().trimEnd('/').ifBlank { "/" }
        require(trimmed.startsWith("/")) { "Rootfs path must be absolute: $path" }

        runtimeBindMounts(root).sortedByDescending { it.target.trimEnd('/').length }.forEach { mount ->
            val target = mount.target.trimEnd('/')
            if (trimmed == target) return RootfsLocation(mount.source, "")
            if (trimmed.startsWith("$target/")) {
                return RootfsLocation(mount.source, trimmed.removePrefix("$target/"))
            }
        }

        if (trimmed == ROOTFS_WORKSPACE_DIR || trimmed.startsWith("$ROOTFS_WORKSPACE_DIR/")) {
            return RootfsLocation(
                rootDir = filesDir(root),
                relativePath = trimmed.removePrefix(ROOTFS_WORKSPACE_DIR).trimStart('/'),
            )
        }

        // 内核伪文件系统: 显式拒绝, 而不是回落到一个必然读不到的物理路径
        KERNEL_FS_MOUNTS.firstOrNull { trimmed == it || trimmed.startsWith("$it/") }?.let {
            error("$it is a kernel filesystem and cannot be read as a file, use workspace_shell instead")
        }

        return RootfsLocation(linuxDir(root), trimmed.trimStart('/'))
    }

    fun rootfsFileSize(root: String, path: String): Long =
        resolveRootfsFile(root, path).also { it.requireReadableFile(path) }.length()

    fun exportRootfsFile(root: String, path: String, outputStream: OutputStream) {
        val file = resolveRootfsFile(root, path)
        file.requireReadableFile(path)
        outputStream.use { out -> file.inputStream().use { it.copyTo(out) } }
    }

    /** Rootfs 内绝对路径对应的宿主机文件, 不检查是否存在 */
    fun resolveRootfsFile(root: String, path: String): File {
        val location = resolveRootfsPath(root, path)
        return fileSystem.resolve(location.rootDir, location.relativePath)
    }

    private fun File.requireReadableFile(path: String) {
        require(exists()) { "File does not exist: $path" }
        require(isFile) { "Path is not a file: $path" }
    }

    fun deleteFile(
        root: String,
        path: String,
        recursive: Boolean = false,
        area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    ): Boolean =
        fileSystem.delete(areaDir(root, area), path, recursive)

    fun moveFile(root: String, source: String, target: String, overwrite: Boolean = false): WorkspaceFileEntry =
        fileSystem.move(filesDir(root), source, target, overwrite)

    fun glob(root: String, pattern: String, path: String = ""): List<WorkspaceFileEntry> =
        fileSystem.glob(filesDir(root), pattern, path)

    fun grep(
        root: String,
        query: String,
        path: String = "",
        regex: Boolean = false,
        ignoreCase: Boolean = true,
        includeGlob: String? = null,
    ): List<WorkspaceSearchMatch> =
        fileSystem.grep(filesDir(root), query, path, regex, ignoreCase, includeGlob)

    fun executeCommand(
        root: String,
        command: String,
        cwd: String = "",
        timeoutMillis: Long = DEFAULT_COMMAND_TIMEOUT_MS,
        stdin: ByteArray? = null,
        shellCompatibilityMode: Boolean = false,
        onOutput: ((String, Boolean) -> Unit)? = null,
    ): WorkspaceCommandResult {
        require(command.isNotBlank()) { "Command is required" }
        val workingDir = fileSystem.resolve(filesDir(root), cwd)
        require(workingDir.exists()) { "Working directory does not exist: $cwd" }
        require(workingDir.isDirectory) { "Working path is not a directory: $cwd" }

        return shellRunner.execute(
            WorkspaceShellContext(
                root = root,
                command = command,
                cwd = cwd,
                filesDir = filesDir(root),
                linuxDir = linuxDir(root),
                tempDir = tempDir(root),
                workingDir = workingDir,
                timeoutMillis = timeoutMillis,
                stdin = stdin,
                bindMounts = runtimeBindMounts(root),
                shellCompatibilityMode = shellCompatibilityMode,
                onOutput = onOutput,
            )
        )
    }

    fun startLocalProcess(root: String, command: String, cwd: String = "", shellCompatibilityMode: Boolean = false): Process {
        val workingDir = fileSystem.resolve(filesDir(root), cwd)
        require(workingDir.isDirectory) { "Working directory does not exist: $cwd" }
        return shellRunner.startProcess(
            WorkspaceShellContext(
                root = root, command = command, cwd = cwd, filesDir = filesDir(root),
                linuxDir = linuxDir(root), tempDir = tempDir(root), workingDir = workingDir,
                timeoutMillis = DEFAULT_COMMAND_TIMEOUT_MS, bindMounts = runtimeBindMounts(root),
                shellCompatibilityMode = shellCompatibilityMode,
            )
        )
    }

    /** 交互式终端启动前的准备: 补齐目录, 并按当前网络刷新 Rootfs 的 DNS 等配置 */
    fun prepareTerminal(root: String, nameservers: List<String>) {
        ensureWorkspace(root)
        runtimeBindMounts(root).forEach { it.source.mkdirs() }
        RootfsPatcher().patch(linuxDir(root), RootfsPatchOptions(nameservers = nameservers))
    }

    fun terminalLaunch(root: String, shellCompatibilityMode: Boolean): WorkspaceTerminalLaunch? =
        shellRunner.terminalLaunch(
            WorkspaceTerminalContext(
                filesDir = filesDir(root),
                linuxDir = linuxDir(root),
                tempDir = tempDir(root),
                bindMounts = runtimeBindMounts(root),
                shellCompatibilityMode = shellCompatibilityMode,
            )
        )

    private fun requireValidRoot(root: String) {
        require(root.matches(ROOT_NAME_REGEX) && root !in setOf(".", "..", SHARED_RUNTIME_DIR)) {
            "Invalid workspace root name: $root"
        }
    }

    private fun areaDir(root: String, area: WorkspaceStorageArea): File = when (area) {
        WorkspaceStorageArea.FILES -> filesDir(root)
        WorkspaceStorageArea.LINUX -> linuxDir(root)
    }

    fun cleanupAllTempDirs() {
        val roots = baseDir.listFiles()?.filter { it.isDirectory } ?: return
        for (dir in roots) {
            val root = dir.name
            if (!root.matches(ROOT_NAME_REGEX) || root == SHARED_RUNTIME_DIR) continue
            // PRoot temp files
            tempDir(root).let { if (it.exists()) it.deleteRecursively() }
            // Rootfs /tmp and /var/tmp
            if (!usesSharedLinux(root)) {
                File(privateLinuxDir(root), "tmp").let { if (it.exists()) it.deleteRecursively() }
                File(privateLinuxDir(root), "var/tmp").let { if (it.exists()) it.deleteRecursively() }
            }
        }
    }

    /** Setup has its own workspace and never executes inside a user project. */
    fun executeSharedCommand(
        command: String,
        timeoutMillis: Long,
        onOutput: ((String, Boolean) -> Unit)? = null,
    ): WorkspaceCommandResult {
        val setup = File(File(baseDir, SHARED_RUNTIME_DIR), "setup").apply { mkdirs() }
        val temp = sharedTempDir().apply { mkdirs() }
        return shellRunner.execute(WorkspaceShellContext(
            root = SHARED_RUNTIME_DIR,
            command = command,
            cwd = "",
            filesDir = setup,
            linuxDir = sharedLinuxDir(),
            tempDir = temp,
            workingDir = setup,
            timeoutMillis = timeoutMillis,
            onOutput = onOutput,
        ))
    }

    companion object {
        private const val FILES_DIR = "files"
        private const val LINUX_DIR = "linux"
        private const val TEMP_DIR = "tmp"
        private const val SHARED_RUNTIME_DIR = ".shared-linux"
        private const val SHARED_MARKER = ".use-shared-linux"
        const val DEFAULT_COMMAND_TIMEOUT_MS = 30_000L

        /** Rootfs 内工作区文件区的挂载点 */
        const val ROOTFS_WORKSPACE_DIR = "/workspace"
        const val PROJECT_ATTACHMENTS_DIR = ".ren-anexos"
        const val MAX_PROJECT_ATTACHMENT_BYTES = 100L * 1024 * 1024

        /** Rootfs 内执行命令时的 HOME */
        const val ROOTFS_HOME_DIR = "/root"

        /** 由宿主机透传的内核伪文件系统, 只能通过 shell 访问 */
        val KERNEL_FS_MOUNTS = listOf("/dev", "/proc", "/sys")

        private val ROOT_NAME_REGEX = Regex("[A-Za-z0-9._-]+")

        /** Rootfs 是否可用, 以 /bin/sh 存在为准 */
        fun isUsableRootfs(linuxDir: File): Boolean =
            linuxDir.isDirectory && linuxDir.hasRootfsEntry("bin/sh")

        /** Rootfs 内使用的 shell: 优先 bash, 没有时 (如 Alpine minirootfs) 回退到 /bin/sh */
        fun rootfsShell(linuxDir: File): String =
            if (linuxDir.hasRootfsEntry("bin/bash")) "/bin/bash" else "/bin/sh"

        // Alpine 等发行版的 /bin/sh 是指向 /bin/busybox 的绝对路径软链, 在宿主机上解析不到目标,
        // 只有 proot 内才能正确解析, 所以软链本身存在即视为存在
        private fun File.hasRootfsEntry(path: String): Boolean {
            val entry = File(this, path)
            return entry.isFile || Files.isSymbolicLink(entry.toPath())
        }
    }
}

/** Rootfs 内绝对路径在宿主机上的落点 */
data class RootfsLocation(
    val rootDir: File,
    val relativePath: String,
)

/** Attachments copied into the project for one conversation: where they are in Linux and what was skipped. */
data class ProjectAttachments(val rootfsDir: String, val names: List<String>, val skipped: List<String>)
