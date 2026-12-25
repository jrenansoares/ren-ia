package br.com.projetoia.app.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    @Test
    fun versionCompareOrdersAlphaNumbersNaturally() {
        assertTrue(Version("0.1.0-alpha17-ren") > Version("0.1.0-alpha16-ren"))
        assertTrue(Version("0.1.0-alpha10-ren") > Version("0.1.0-alpha9-ren"))
        assertTrue(Version("0.1.0-alpha100-ren") > Version("0.1.0-alpha99-ren"))
        assertTrue(Version("0.1.0") > Version("0.1.0-alpha17-ren"))
        assertEquals(0, Version("v0.1.0-alpha17-ren").compareTo(Version("0.1.0-alpha17-ren")))
    }

    @Test
    fun parseLatestGitHubReleaseSelectsHighestPrereleaseArm64ApkOnly() {
        val sampleJson = """
            [
              {
                "tag_name": "0.1.0-alpha18-ren",
                "draft": true,
                "prerelease": true,
                "published_at": "2026-12-25T05:00:00Z",
                "html_url": "https://github.com/jrenansoares/ren-ia/releases/tag/0.1.0-alpha18-ren",
                "body": "Draft release",
                "assets": [
                  {
                    "name": "ren-0.1.0-alpha18-ren-arm64.apk",
                    "size": 17000000,
                    "browser_download_url": "https://github.com/jrenansoares/ren-ia/releases/download/0.1.0-alpha18-ren/ren-0.1.0-alpha18-ren-arm64.apk"
                  }
                ]
              },
              {
                "tag_name": "0.1.0-alpha16-ren",
                "draft": false,
                "prerelease": true,
                "published_at": "2026-12-24T06:48:00Z",
                "html_url": "https://github.com/jrenansoares/ren-ia/releases/tag/0.1.0-alpha16-ren",
                "body": "Alpha 16",
                "assets": [
                  {
                    "name": "ren-0.1.0-alpha16-ren-arm64.apk",
                    "size": 17918964,
                    "browser_download_url": "https://github.com/jrenansoares/ren-ia/releases/download/0.1.0-alpha16-ren/ren-0.1.0-alpha16-ren-arm64.apk"
                  }
                ]
              },
              {
                "tag_name": "0.1.0-alpha17-ren",
                "draft": false,
                "prerelease": true,
                "published_at": "2026-12-25T04:40:00Z",
                "html_url": "https://github.com/jrenansoares/ren-ia/releases/tag/0.1.0-alpha17-ren",
                "body": "## Ren 0.1.0-alpha17-ren\n- SHA-256 do APK: `0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef`",
                "assets": [
                  {
                    "name": "mapping-0.1.0-alpha17-ren.txt",
                    "size": 500000,
                    "browser_download_url": "https://github.com/jrenansoares/ren-ia/releases/download/0.1.0-alpha17-ren/mapping-0.1.0-alpha17-ren.txt"
                  },
                  {
                    "name": "SHA256SUMS.txt",
                    "size": 100,
                    "browser_download_url": "https://github.com/jrenansoares/ren-ia/releases/download/0.1.0-alpha17-ren/SHA256SUMS.txt"
                  },
                  {
                    "name": "ren-0.1.0-alpha17-ren-arm64.apk",
                    "size": 17062200,
                    "browser_download_url": "https://github.com/jrenansoares/ren-ia/releases/download/0.1.0-alpha17-ren/ren-0.1.0-alpha17-ren-arm64.apk"
                  }
                ]
              }
            ]
        """.trimIndent()

        val info = parseLatestGitHubRelease(sampleJson)
        assertNotNull(info)
        assertEquals("0.1.0-alpha17-ren", info!!.version)
        assertEquals(1, info.downloads.size)
        val apk = info.downloads.first()
        assertEquals("ren-0.1.0-alpha17-ren-arm64.apk", apk.name)
        assertEquals(17062200L, apk.sizeBytes)
        assertEquals(
            "https://github.com/jrenansoares/ren-ia/releases/download/0.1.0-alpha17-ren/SHA256SUMS.txt",
            apk.sha256Url,
        )
        assertEquals(
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            apk.expectedSha256,
        )
    }

    @Test
    fun parseLatestGitHubReleaseRejectsUntrustedDownloadUrls() {
        val maliciousJson = """
            [
              {
                "tag_name": "9.9.9",
                "draft": false,
                "prerelease": false,
                "published_at": "2026-12-25T05:00:00Z",
                "html_url": "https://evil.example/release",
                "body": "fake",
                "assets": [
                  {
                    "name": "ren-9.9.9-arm64.apk",
                    "size": 1024,
                    "browser_download_url": "https://evil.example/ren.apk"
                  }
                ]
              }
            ]
        """.trimIndent()

        assertNull(parseLatestGitHubRelease(maliciousJson))
    }

    @Test
    fun parseSha256SumsMatchesFilenameAndIgnoresMalformedLines() {
        val sha = "a".repeat(64)
        val sums = """
            not-a-valid-line
            $sha  ren-0.1.0-alpha17-ren-arm64.apk
            ${"b".repeat(64)} *other.apk
        """.trimIndent()

        assertEquals(sha, parseSha256Sums(sums, "ren-0.1.0-alpha17-ren-arm64.apk"))
        assertNull(parseSha256Sums(sums, "missing.apk"))
    }

    @Test
    fun sanitizeApkFileNameBlocksTraversal() {
        assertEquals("evil.apk", sanitizeApkFileName("../../evil.apk"))
        assertEquals("ren_17.apk", sanitizeApkFileName("ren 17"))
    }

    @Test
    fun isAllowedGitHubDownloadUrlEnforcesHttpsAndPinnedHosts() {
        assertTrue(isAllowedGitHubDownloadUrl("https://github.com/jrenansoares/ren-ia/releases/download/a/b.apk"))
        assertTrue(isAllowedGitHubDownloadUrl("https://objects.githubusercontent.com/github-production-release-asset/foo"))
        assertTrue(isAllowedGitHubDownloadUrl("https://release-assets.githubusercontent.com/foo"))
        assertFalse(isAllowedGitHubDownloadUrl("http://github.com/jrenansoares/ren-ia/releases/download/a/b.apk"))
        assertFalse(isAllowedGitHubDownloadUrl("https://github.com.evil.com/b.apk"))
        assertFalse(isAllowedGitHubDownloadUrl("file:///sdcard/evil.apk"))
    }
}
