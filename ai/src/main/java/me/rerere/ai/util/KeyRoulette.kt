package me.rerere.ai.util

import android.content.Context
import java.io.File

/**
 * Resolves the single explicit credential for one request.
 *
 * Fase 0 removed invisible rotation: a provider field may still contain several
 * legacy keys, but the routing layer expands them into separate logical
 * credentials and passes a provider copy carrying exactly one key. Any direct
 * call that still receives several keys deterministically uses the first one;
 * it never picks at random and never persists keys or usage timestamps.
 */
interface KeyRoulette {
    fun next(keys: String, providerId: String = ""): String

    companion object {
        fun default(): KeyRoulette = DeterministicKeyRoulette

        /**
         * Compatibility entry point. Deletes the legacy plaintext cache
         * (`lru_key_roulette.json`, which stored raw API keys) and returns the
         * deterministic resolver. No cache file is ever recreated.
         */
        fun lru(context: Context): KeyRoulette = lru(context.cacheDir)

        fun lru(cacheDir: File): KeyRoulette {
            runCatching { File(cacheDir, LEGACY_LRU_CACHE_FILE).delete() }
            return DeterministicKeyRoulette
        }
    }
}

private const val LEGACY_LRU_CACHE_FILE = "lru_key_roulette.json"

private val SPLIT_KEY_REGEX = "[\\s,]+".toRegex()

/** Splits a legacy multi-key field into separate logical credentials, in order. */
fun splitApiKeys(keys: String): List<String> {
    // Fast path: the overwhelmingly common single key (identity lookups
    // split per model) skips the regex entirely.
    val trimmed = keys.trim()
    if (trimmed.isEmpty()) return emptyList()
    if (trimmed.none { it.isWhitespace() || it == ',' }) return listOf(trimmed)
    return keys.split(SPLIT_KEY_REGEX).map { it.trim() }.filter { it.isNotBlank() }.distinct()
}

private object DeterministicKeyRoulette : KeyRoulette {
    override fun next(keys: String, providerId: String): String =
        splitApiKeys(keys).firstOrNull() ?: keys.trim()
}
