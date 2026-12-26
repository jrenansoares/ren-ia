package me.rerere.ai.util

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyRouletteTest {
    @Test
    fun selectionIsDeterministicAndNeverRotates() {
        val roulette = KeyRoulette.default()
        repeat(20) {
            assertEquals("fake-key-one", roulette.next("fake-key-one, fake-key-two\nfake-key-three", "provider"))
        }
        assertEquals("", roulette.next("", "provider"))
        assertEquals("fake-key-one", roulette.next(" fake-key-one ", "provider"))
    }

    @Test
    fun splitApiKeysKeepsEachCredentialSeparate() {
        assertEquals(
            listOf("fake-key-one", "fake-key-two", "fake-key-three"),
            splitApiKeys("fake-key-one, fake-key-two\nfake-key-three fake-key-one"),
        )
        assertEquals(emptyList<String>(), splitApiKeys("  , \n "))
    }

    @Test
    fun legacyCacheWithPlaintextKeysIsDeletedAndNeverRecreated() {
        val cacheDir = Files.createTempDirectory("ren-key-cache").toFile()
        try {
            val legacy = File(cacheDir, "lru_key_roulette.json")
            legacy.writeText("""{"provider":{"fake-secret-key":123}}""")
            val roulette = KeyRoulette.lru(cacheDir)
            assertFalse(legacy.exists())
            assertEquals("fake-secret-key", roulette.next("fake-secret-key, fake-other-key", "provider"))
            assertFalse(legacy.exists())
            val leaked = cacheDir.walkTopDown().filter { it.isFile }.any { it.readText().contains("fake-secret-key") }
            assertFalse(leaked)
            assertTrue(cacheDir.listFiles().isNullOrEmpty())
        } finally {
            cacheDir.deleteRecursively()
        }
    }
}
