package br.com.projetoia.app.utils

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import br.com.projetoia.app.AppScope
import br.com.projetoia.app.BuildConfig
import br.com.projetoia.app.R
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.net.URI
import java.security.MessageDigest
import java.util.Locale

private const val GITHUB_OWNER = "jrenansoares"
private const val GITHUB_REPO = "ren-ia"
internal const val REN_RELEASES_API_URL =
    "https://api.github.com/repos/$GITHUB_OWNER/$GITHUB_REPO/releases?per_page=10"
const val REN_RELEASES_WEB_URL =
    "https://github.com/$GITHUB_OWNER/$GITHUB_REPO/releases"
private const val AUTO_CHECK_INTERVAL_MS = 30L * 60L * 1000L
private const val MAX_APK_SIZE_BYTES = 250L * 1024L * 1024L

private val githubJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
}

private val ALLOWED_GITHUB_HOSTS = setOf(
    "github.com",
    "api.github.com",
    "objects.githubusercontent.com",
    "release-assets.githubusercontent.com",
)

sealed interface UpdateInstallState {
    data object Idle : UpdateInstallState
    data class Downloading(
        val fileName: String,
        val bytesRead: Long,
        val totalBytes: Long?,
    ) : UpdateInstallState

    data class Verifying(val fileName: String) : UpdateInstallState
    data class ReadyToInstall(val fileName: String, val sha256: String) : UpdateInstallState
    data class PermissionRequired(val fileName: String) : UpdateInstallState
    data class Error(val message: String, val fallbackUrl: String? = null) : UpdateInstallState
}

class UpdateChecker(
    private val client: OkHttpClient,
    private val appScope: AppScope,
) {
    private val _updateState = MutableStateFlow<UiState<UpdateInfo>>(UiState.Idle)
    val updateState: StateFlow<UiState<UpdateInfo>> = _updateState.asStateFlow()

    private val _installState = MutableStateFlow<UpdateInstallState>(UpdateInstallState.Idle)
    val installState: StateFlow<UpdateInstallState> = _installState.asStateFlow()

    @Volatile
    private var lastCheckedElapsedMs: Long = 0L

    @Volatile
    private var lastVerifiedApkFile: File? = null

    @Volatile
    private var lastVerifiedSha256: String? = null

    private var checkJob: Job? = null
    private var downloadJob: Job? = null

    fun checkIfStale() {
        if (BuildConfig.IS_PLAY_STORE) return
        val now = SystemClock.elapsedRealtime()
        if (lastCheckedElapsedMs > 0L && now - lastCheckedElapsedMs < AUTO_CHECK_INTERVAL_MS) {
            return
        }
        checkForUpdates(force = false)
    }

    fun checkForUpdates(force: Boolean = true) {
        if (BuildConfig.IS_PLAY_STORE) {
            _updateState.value = UiState.Idle
            return
        }
        if (checkJob?.isActive == true) return
        if (!force) {
            val now = SystemClock.elapsedRealtime()
            if (lastCheckedElapsedMs > 0L && now - lastCheckedElapsedMs < AUTO_CHECK_INTERVAL_MS) {
                return
            }
        }
        checkJob = appScope.launch(Dispatchers.IO) {
            _updateState.value = UiState.Loading
            try {
                val request = Request.Builder()
                    .url(REN_RELEASES_API_URL)
                    .header("Accept", "application/vnd.github+json")
                    .header("X-GitHub-Api-Version", "2022-11-28")
                    .header("User-Agent", "Ren-Android/${BuildConfig.VERSION_NAME}")
                    .build()

                client.newCall(request).execute().use { response ->
                    val body = response.body.string()
                    if (response.code == 403 || response.code == 429) {
                        val remaining = response.header("X-RateLimit-Remaining")
                        if (remaining == "0" || response.code == 429) {
                            _updateState.value = UiState.Error(UpdateRateLimitException())
                            return@launch
                        }
                    }
                    if (!response.isSuccessful) {
                        _updateState.value = UiState.Error(
                            IllegalStateException("HTTP ${response.code}")
                        )
                        return@launch
                    }
                    lastCheckedElapsedMs = SystemClock.elapsedRealtime()
                    val latest = parseLatestGitHubRelease(
                        jsonBody = body,
                        supportedAbis = Build.SUPPORTED_ABIS.toList(),
                    )
                    if (latest != null) {
                        _updateState.value = UiState.Success(latest)
                    } else {
                        _updateState.value = UiState.Idle
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _updateState.value = UiState.Error(e)
            }
        }
    }

    fun downloadUpdate(context: Context, download: UpdateDownload) {
        if (BuildConfig.IS_PLAY_STORE) return
        if (downloadJob?.isActive == true) return
        val appContext = context.applicationContext
        val safeName = sanitizeApkFileName(download.name)
        if (!isAllowedGitHubDownloadUrl(download.url)) {
            _installState.value = UpdateInstallState.Error(
                message = appContext.getString(R.string.update_error_untrusted_url),
                fallbackUrl = REN_RELEASES_WEB_URL,
            )
            return
        }

        downloadJob = appScope.launch(Dispatchers.IO) {
            val updatesDir = File(appContext.cacheDir, "updates").apply { mkdirs() }
            val tempFile = File(updatesDir, "$safeName.part")
            val finalFile = File(updatesDir, safeName)
            try {
                // Clean older update APKs to avoid wasting cache storage.
                updatesDir.listFiles()?.forEach { existing ->
                    if (existing != tempFile && existing != finalFile) {
                        existing.delete()
                    }
                }
                tempFile.delete()

                _installState.value = UpdateInstallState.Downloading(
                    fileName = safeName,
                    bytesRead = 0L,
                    totalBytes = download.sizeBytes,
                )

                val expectedSha256 = resolveExpectedSha256(download)

                val request = Request.Builder()
                    .url(download.url)
                    .header("User-Agent", "Ren-Android/${BuildConfig.VERSION_NAME}")
                    .build()

                val computedSha256 = client.newCall(request).execute().use { response ->
                    val finalUrl = response.request.url.toString()
                    if (!isAllowedGitHubDownloadUrl(finalUrl)) {
                        throw SecurityException(appContext.getString(R.string.update_error_untrusted_url))
                    }
                    if (!response.isSuccessful) {
                        throw IllegalStateException("HTTP ${response.code}")
                    }
                    val responseBody = response.body
                    val total = responseBody.contentLength().takeIf { it > 0L } ?: download.sizeBytes
                    if (total != null && total > MAX_APK_SIZE_BYTES) {
                        throw IllegalStateException(appContext.getString(R.string.update_error_file_too_large))
                    }

                    val digest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(16 * 1024)
                    var readTotal = 0L
                    var lastEmit = 0L

                    responseBody.byteStream().use { input ->
                        FileOutputStream(tempFile).use { output ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                readTotal += read
                                if (readTotal > MAX_APK_SIZE_BYTES) {
                                    throw IllegalStateException(appContext.getString(R.string.update_error_file_too_large))
                                }
                                digest.update(buffer, 0, read)
                                output.write(buffer, 0, read)
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastEmit >= 120L) {
                                    lastEmit = now
                                    _installState.value = UpdateInstallState.Downloading(
                                        fileName = safeName,
                                        bytesRead = readTotal,
                                        totalBytes = total,
                                    )
                                }
                            }
                            output.flush()
                        }
                    }
                    _installState.value = UpdateInstallState.Downloading(
                        fileName = safeName,
                        bytesRead = readTotal,
                        totalBytes = total ?: readTotal,
                    )
                    digest.digest().toHexLower()
                }

                _installState.value = UpdateInstallState.Verifying(safeName)

                if (expectedSha256 != null && !computedSha256.equals(expectedSha256, ignoreCase = true)) {
                    tempFile.delete()
                    _installState.value = UpdateInstallState.Error(
                        message = appContext.getString(R.string.update_error_sha256_mismatch),
                        fallbackUrl = REN_RELEASES_WEB_URL,
                    )
                    return@launch
                }

                val signatureCheckError = verifyApkPackageAndSignature(appContext, tempFile)
                if (signatureCheckError != null) {
                    tempFile.delete()
                    _installState.value = UpdateInstallState.Error(
                        message = signatureCheckError,
                        fallbackUrl = REN_RELEASES_WEB_URL,
                    )
                    return@launch
                }

                finalFile.delete()
                if (!tempFile.renameTo(finalFile)) {
                    tempFile.copyTo(finalFile, overwrite = true)
                    tempFile.delete()
                }
                lastVerifiedApkFile = finalFile
                lastVerifiedSha256 = computedSha256

                withContext(Dispatchers.Main) {
                    launchInstallerOrRequestPermission(appContext, finalFile, computedSha256)
                }
            } catch (e: CancellationException) {
                tempFile.delete()
                _installState.value = UpdateInstallState.Idle
                throw e
            } catch (e: Exception) {
                tempFile.delete()
                _installState.value = UpdateInstallState.Error(
                    message = e.message ?: appContext.getString(R.string.update_card_unknown_error),
                    fallbackUrl = download.url,
                )
            }
        }
    }

    fun installCachedUpdate(context: Context) {
        val file = lastVerifiedApkFile
        val sha = lastVerifiedSha256
        if (file == null || !file.isFile || sha == null) {
            _installState.value = UpdateInstallState.Idle
            return
        }
        launchInstallerOrRequestPermission(context.applicationContext, file, sha)
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        _installState.value = UpdateInstallState.Idle
    }

    fun resetInstallState() {
        if (downloadJob?.isActive != true) {
            _installState.value = UpdateInstallState.Idle
        }
    }

    private fun resolveExpectedSha256(download: UpdateDownload): String? {
        val checksumUrl = download.sha256Url
        if (checksumUrl != null && isAllowedGitHubDownloadUrl(checksumUrl)) {
            runCatching {
                val request = Request.Builder()
                    .url(checksumUrl)
                    .header("User-Agent", "Ren-Android/${BuildConfig.VERSION_NAME}")
                    .build()
                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful && isAllowedGitHubDownloadUrl(response.request.url.toString())) {
                        val parsed = parseSha256Sums(response.body.string(), download.name)
                        if (parsed != null) return parsed
                    }
                }
            }
        }
        return download.expectedSha256
    }

    private fun launchInstallerOrRequestPermission(
        context: Context,
        apkFile: File,
        sha256: String,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            _installState.value = UpdateInstallState.PermissionRequired(apkFile.name)
            runCatching {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    "package:${context.packageName}".toUri(),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(settingsIntent)
            }
            return
        }

        runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(installIntent)
            _installState.value = UpdateInstallState.ReadyToInstall(apkFile.name, sha256)
        }.onFailure { err ->
            _installState.value = UpdateInstallState.Error(
                message = err.message ?: context.getString(R.string.update_card_unknown_error),
                fallbackUrl = REN_RELEASES_WEB_URL,
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyApkPackageAndSignature(context: Context, apkFile: File): String? {
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val archiveInfo = pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
            ?: return context.getString(R.string.update_error_invalid_apk)

        if (archiveInfo.packageName != context.packageName) {
            return context.getString(R.string.update_error_signature_mismatch)
        }

        val installedInfo = pm.getPackageInfo(context.packageName, flags)
        val installedDigests = extractSigningDigests(installedInfo)
        val archiveDigests = extractSigningDigests(archiveInfo)
        if (installedDigests.isEmpty() || archiveDigests.isEmpty() || installedDigests != archiveDigests) {
            return context.getString(R.string.update_error_signature_mismatch)
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun extractSigningDigests(info: android.content.pm.PackageInfo): Set<String> {
        val sigs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = info.signingInfo ?: return emptySet()
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
        } else {
            info.signatures
        } ?: return emptySet()

        val md = MessageDigest.getInstance("SHA-256")
        return sigs.mapTo(LinkedHashSet()) { sig ->
            md.reset()
            md.digest(sig.toByteArray()).toHexLower()
        }
    }
}

class UpdateRateLimitException : Exception("GitHub API rate limit exceeded")

@Serializable
private data class GitHubReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    val name: String = "",
    val body: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    @SerialName("published_at") val publishedAt: String = "",
    @SerialName("html_url") val htmlUrl: String = "",
    val assets: List<GitHubAssetDto> = emptyList(),
)

@Serializable
private data class GitHubAssetDto(
    val name: String = "",
    val size: Long = 0L,
    @SerialName("browser_download_url") val downloadUrl: String = "",
)

@Serializable
data class UpdateDownload(
    val name: String,
    val url: String,
    val size: String,
    val sizeBytes: Long? = null,
    val sha256Url: String? = null,
    val expectedSha256: String? = null,
)

@Serializable
data class UpdateInfo(
    val version: String,
    val publishedAt: String,
    val changelog: String,
    val downloads: List<UpdateDownload>,
    val releaseUrl: String = REN_RELEASES_WEB_URL,
    val prerelease: Boolean = false,
)

internal fun isAllowedGitHubDownloadUrl(rawUrl: String): Boolean {
    val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
    if (!uri.scheme.equals("https", ignoreCase = true)) return false
    val host = uri.host?.lowercase(Locale.ROOT) ?: return false
    return host in ALLOWED_GITHUB_HOSTS || host.endsWith(".githubusercontent.com")
}

internal fun sanitizeApkFileName(rawName: String): String {
    val base = rawName.substringAfterLast('/').substringAfterLast('\\')
    val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "_").trimStart('.')
    val withBase = cleaned.ifBlank { "ren-update.apk" }
    return if (withBase.endsWith(".apk", ignoreCase = true)) withBase else "$withBase.apk"
}

internal fun parseSha256Sums(content: String, targetFileName: String): String? {
    val wantedBase = targetFileName.substringAfterLast('/').substringAfterLast('\\')
    val lineRegex = Regex("^([0-9a-fA-F]{64})\\s+[*]?(.+)$")
    for (rawLine in content.lineSequence()) {
        val match = lineRegex.matchEntire(rawLine.trim()) ?: continue
        val hash = match.groupValues[1].lowercase(Locale.ROOT)
        val fileName = match.groupValues[2].trim().substringAfterLast('/').substringAfterLast('\\')
        if (fileName.equals(wantedBase, ignoreCase = true)) {
            return hash
        }
    }
    return null
}

internal fun extractSha256FromReleaseBody(body: String): String? {
    val match = Regex("SHA-256[^`\\n]*`([0-9a-fA-F]{64})`", RegexOption.IGNORE_CASE).find(body)
        ?: return null
    return match.groupValues[1].lowercase(Locale.ROOT)
}

internal fun parseLatestGitHubRelease(
    jsonBody: String,
    supportedAbis: List<String> = listOf("arm64-v8a"),
): UpdateInfo? {
    val releases = githubJson.decodeFromString<List<GitHubReleaseDto>>(jsonBody)
    val candidates = releases
        .filter { !it.draft && it.tagName.isNotBlank() }
        .mapNotNull { release ->
            val apkAssets = release.assets.filter { asset ->
                asset.name.endsWith(".apk", ignoreCase = true) &&
                    isAllowedGitHubDownloadUrl(asset.downloadUrl)
            }
            if (apkAssets.isEmpty()) return@mapNotNull null

            val wantsArm64 = supportedAbis.any { it.contains("arm64", ignoreCase = true) }
            val preferredApks = if (wantsArm64) {
                apkAssets.filter { it.name.contains("arm64", ignoreCase = true) }
                    .ifEmpty { apkAssets }
            } else {
                apkAssets
            }

            val checksumAssetUrl = release.assets
                .firstOrNull {
                    it.name.equals("SHA256SUMS.txt", ignoreCase = true) &&
                        isAllowedGitHubDownloadUrl(it.downloadUrl)
                }
                ?.downloadUrl
            val bodySha256 = extractSha256FromReleaseBody(release.body)

            val downloads = preferredApks.map { asset ->
                UpdateDownload(
                    name = asset.name,
                    url = asset.downloadUrl,
                    size = formatByteSize(asset.size),
                    sizeBytes = asset.size.takeIf { it > 0L },
                    sha256Url = checksumAssetUrl,
                    expectedSha256 = if (preferredApks.size == 1) bodySha256 else null,
                )
            }
            val cleanVersion = release.tagName.trim().removePrefix("v").removePrefix("V")
            UpdateInfo(
                version = cleanVersion,
                publishedAt = release.publishedAt,
                changelog = release.body.trim(),
                downloads = downloads,
                releaseUrl = release.htmlUrl.takeIf { isAllowedGitHubDownloadUrl(it) } ?: REN_RELEASES_WEB_URL,
                prerelease = release.prerelease,
            )
        }

    return candidates.maxWithOrNull(compareBy { Version(it.version) })
}

internal fun formatByteSize(bytes: Long): String {
    if (bytes <= 0L) return ""
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) {
        String.format(Locale.US, "%.2f MB", mb)
    } else {
        String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    }
}

private fun ByteArray.toHexLower(): String = joinToString("") { "%02x".format(it) }

/**
 * SemVer + natural numeric prerelease comparator (handles alpha9 < alpha16 < alpha17 < alpha100 < release).
 */
@JvmInline
value class Version(val value: String) : Comparable<Version> {

    private fun parse(): ParsedVersion {
        val cleaned = value.trim().removePrefix("v").removePrefix("V")
        val withoutBuild = cleaned.split("+").first()
        val hyphenIndex = withoutBuild.indexOf('-')
        val (coreStr, prereleaseStr) = if (hyphenIndex >= 0) {
            withoutBuild.substring(0, hyphenIndex) to withoutBuild.substring(hyphenIndex + 1)
        } else {
            withoutBuild to null
        }
        val core = coreStr.split(".").map { it.toIntOrNull() ?: 0 }
        val prerelease = prereleaseStr?.split('.', '-')?.filter { it.isNotEmpty() }
        return ParsedVersion(core, prerelease)
    }

    override fun compareTo(other: Version): Int {
        val a = this.parse()
        val b = other.parse()

        val maxLen = maxOf(a.core.size, b.core.size)
        for (i in 0 until maxLen) {
            val ap = if (i < a.core.size) a.core[i] else 0
            val bp = if (i < b.core.size) b.core[i] else 0
            if (ap != bp) return ap.compareTo(bp)
        }

        val aPre = a.prerelease
        val bPre = b.prerelease
        return when {
            aPre == null && bPre == null -> 0
            aPre != null && bPre == null -> -1
            aPre == null && bPre != null -> 1
            else -> comparePrerelease(aPre!!, bPre!!)
        }
    }

    companion object {
        private val TOKEN_REGEX = Regex("\\d+|\\D+")

        fun compare(version1: String, version2: String): Int {
            return Version(version1).compareTo(Version(version2))
        }

        private fun comparePrerelease(a: List<String>, b: List<String>): Int {
            val maxLen = maxOf(a.size, b.size)
            for (i in 0 until maxLen) {
                if (i >= a.size) return -1
                if (i >= b.size) return 1

                val cmp = compareNaturalToken(a[i], b[i])
                if (cmp != 0) return cmp
            }
            return 0
        }

        private fun compareNaturalToken(left: String, right: String): Int {
            val leftParts = TOKEN_REGEX.findAll(left).map { it.value }.toList()
            val rightParts = TOKEN_REGEX.findAll(right).map { it.value }.toList()
            val maxLen = maxOf(leftParts.size, rightParts.size)
            for (i in 0 until maxLen) {
                if (i >= leftParts.size) return -1
                if (i >= rightParts.size) return 1
                val lp = leftParts[i]
                val rp = rightParts[i]
                val ln = lp.toLongOrNull()
                val rn = rp.toLongOrNull()
                val cmp = when {
                    ln != null && rn != null -> ln.compareTo(rn)
                    ln != null -> -1
                    rn != null -> 1
                    else -> lp.compareTo(rp, ignoreCase = true)
                }
                if (cmp != 0) return cmp
            }
            return 0
        }
    }
}

private data class ParsedVersion(
    val core: List<Int>,
    val prerelease: List<String>?,
)

operator fun String.compareTo(other: Version): Int = Version(this).compareTo(other)
operator fun Version.compareTo(other: String): Int = this.compareTo(Version(other))
