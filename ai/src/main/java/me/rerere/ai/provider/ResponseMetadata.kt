package me.rerere.ai.provider

import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.Serializable
import okhttp3.Headers
import okhttp3.Response
import kotlin.math.ceil

private const val MAX_BOUNDED_DELAY_MS = 86_400_000L
private const val MAX_MODEL_NAME_LENGTH = 200

/**
 * Structured rate-limit and quota metadata parsed from known HTTP headers.
 * Never retains raw header maps, response bodies, prompts or credentials.
 */
@Serializable
data class RateLimitInfo(
    val remainingRequests: Long? = null,
    val limitRequests: Long? = null,
    val resetRequestsMs: Long? = null,
    val remainingTokens: Long? = null,
    val limitTokens: Long? = null,
    val resetTokensMs: Long? = null,
    val retryAfterMs: Long? = null,
) {
    fun isEmpty(): Boolean =
        remainingRequests == null &&
            limitRequests == null &&
            resetRequestsMs == null &&
            remainingTokens == null &&
            limitTokens == null &&
            resetTokensMs == null &&
            retryAfterMs == null
}

/**
 * Structured metadata extracted from a provider HTTP response (success, stream open, or HTTP error).
 * Never retains upstream bodies, prompts, headers or credentials.
 */
@Serializable
data class ProviderResponseMetadata(
    val httpStatus: Int? = null,
    val actualModel: String? = null,
    val rateLimit: RateLimitInfo? = null,
)

internal fun sanitizeActualModel(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty() || trimmed.length > MAX_MODEL_NAME_LENGTH) return null
    if (trimmed.any { it.isISOControl() }) return null
    return trimmed
}

internal fun parseRetryAfterMs(headers: Headers, nowMs: Long = System.currentTimeMillis()): Long? {
    headers["retry-after-ms"]?.trim()?.toDoubleOrNull()?.takeIf { it >= 0.0 }?.let { ms ->
        return ceil(ms).toLong().coerceIn(0L, MAX_BOUNDED_DELAY_MS)
    }
    val raw = headers["Retry-After"]?.trim() ?: return null
    raw.toLongOrNull()?.takeIf { it >= 0L }?.let { seconds ->
        return seconds.coerceAtMost(MAX_BOUNDED_DELAY_MS / 1_000L) * 1_000L
    }
    raw.toDoubleOrNull()?.takeIf { it >= 0.0 && it.isFinite() }?.let { seconds ->
        val ms = ceil(seconds * 1_000.0)
        return if (ms >= MAX_BOUNDED_DELAY_MS.toDouble()) MAX_BOUNDED_DELAY_MS else ms.toLong().coerceAtLeast(0L)
    }
    return runCatching {
        val epochMs = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        (epochMs - nowMs).coerceIn(0L, MAX_BOUNDED_DELAY_MS)
    }.getOrNull()
}

private val DURATION_SEGMENT_REGEX = Regex("(\\d+(?:\\.\\d+)?)(ms|s|m|h|d)", RegexOption.IGNORE_CASE)

/**
 * Parses known reset header formats into a bounded delay in milliseconds from [nowMs]:
 * - Go/OpenAI/Groq durations (`"500ms"`, `"12s"`, `"1m30s"`, `"2h15m3.5s"`)
 * - Numeric relative seconds (`"60"`), Unix epoch seconds (`>= 1e9`), or Unix epoch ms (`>= 1e10`, e.g. OpenRouter)
 * - RFC 3339 / ISO-8601 timestamps (e.g. Anthropic `anthropic-ratelimit-*-reset`)
 * - RFC 1123 HTTP-date
 */
internal fun parseResetDelayMs(raw: String?, nowMs: Long = System.currentTimeMillis()): Long? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null

    // Pure numeric value: relative seconds, epoch seconds, or epoch milliseconds.
    trimmed.toDoubleOrNull()?.takeIf { it >= 0.0 && it.isFinite() }?.let { number ->
        return when {
            number >= 10_000_000_000.0 -> (number.toLong() - nowMs).coerceIn(0L, MAX_BOUNDED_DELAY_MS)
            number >= 1_000_000_000.0 -> (number.toLong() * 1_000L - nowMs).coerceIn(0L, MAX_BOUNDED_DELAY_MS)
            else -> {
                val ms = ceil(number * 1_000.0)
                if (ms >= MAX_BOUNDED_DELAY_MS.toDouble()) MAX_BOUNDED_DELAY_MS else ms.toLong().coerceAtLeast(0L)
            }
        }
    }

    // Duration segments like "1m30s", "2m59.56s", "500ms".
    val matches = DURATION_SEGMENT_REGEX.findAll(trimmed).toList()
    if (matches.isNotEmpty() && matches.joinToString("") { it.value }.equals(trimmed, ignoreCase = true)) {
        var totalMs = 0.0
        for (match in matches) {
            val value = match.groupValues[1].toDoubleOrNull() ?: return null
            val unit = match.groupValues[2].lowercase(Locale.ROOT)
            val multiplier = when (unit) {
                "ms" -> 1.0
                "s" -> 1_000.0
                "m" -> 60_000.0
                "h" -> 3_600_000.0
                "d" -> 86_400_000.0
                else -> return null
            }
            totalMs += value * multiplier
            if (totalMs >= MAX_BOUNDED_DELAY_MS.toDouble()) return MAX_BOUNDED_DELAY_MS
        }
        return ceil(totalMs).toLong().coerceIn(0L, MAX_BOUNDED_DELAY_MS)
    }

    // ISO-8601 / RFC 3339 instant (e.g. Anthropic).
    runCatching {
        val epochMs = Instant.parse(trimmed).toEpochMilli()
        return (epochMs - nowMs).coerceIn(0L, MAX_BOUNDED_DELAY_MS)
    }

    // RFC 1123 HTTP date.
    return runCatching {
        val epochMs = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        (epochMs - nowMs).coerceIn(0L, MAX_BOUNDED_DELAY_MS)
    }.getOrNull()
}

private fun Headers.firstNonNegativeLong(vararg names: String): Long? {
    for (name in names) {
        val value = this[name]?.trim()?.toLongOrNull()
        if (value != null && value >= 0L) return value
    }
    return null
}

private fun Headers.firstResetMs(nowMs: Long, vararg names: String): Long? {
    for (name in names) {
        val parsed = parseResetDelayMs(this[name], nowMs)
        if (parsed != null) return parsed
    }
    return null
}

/** Parses known rate-limit and quota headers across OpenAI, Groq, OpenRouter, Anthropic, Cerebras, Mistral and IETF formats. */
fun parseRateLimitInfo(headers: Headers, nowMs: Long = System.currentTimeMillis()): RateLimitInfo? {
    val retryAfterMs = parseRetryAfterMs(headers, nowMs)

    val remainingRequests = headers.firstNonNegativeLong(
        "x-ratelimit-remaining-requests",
        "anthropic-ratelimit-requests-remaining",
        "x-ratelimit-remaining",
        "ratelimit-remaining",
    )
    val limitRequests = headers.firstNonNegativeLong(
        "x-ratelimit-limit-requests",
        "anthropic-ratelimit-requests-limit",
        "x-ratelimit-limit",
        "ratelimit-limit",
    )
    val resetRequestsMs = headers.firstResetMs(
        nowMs,
        "x-ratelimit-reset-requests",
        "anthropic-ratelimit-requests-reset",
        "x-ratelimit-reset",
        "ratelimit-reset",
    )

    val anthropicMinRemainingTokens = listOfNotNull(
        headers.firstNonNegativeLong("anthropic-ratelimit-input-tokens-remaining"),
        headers.firstNonNegativeLong("anthropic-ratelimit-output-tokens-remaining"),
    ).minOrNull()
    val remainingTokens = headers.firstNonNegativeLong(
        "x-ratelimit-remaining-tokens",
        "anthropic-ratelimit-tokens-remaining",
    ) ?: anthropicMinRemainingTokens

    val anthropicMinLimitTokens = listOfNotNull(
        headers.firstNonNegativeLong("anthropic-ratelimit-input-tokens-limit"),
        headers.firstNonNegativeLong("anthropic-ratelimit-output-tokens-limit"),
    ).minOrNull()
    val limitTokens = headers.firstNonNegativeLong(
        "x-ratelimit-limit-tokens",
        "anthropic-ratelimit-tokens-limit",
    ) ?: anthropicMinLimitTokens

    val resetTokensMs = headers.firstResetMs(
        nowMs,
        "x-ratelimit-reset-tokens",
        "anthropic-ratelimit-tokens-reset",
        "anthropic-ratelimit-input-tokens-reset",
        "anthropic-ratelimit-output-tokens-reset",
    )

    val info = RateLimitInfo(
        remainingRequests = remainingRequests,
        limitRequests = limitRequests,
        resetRequestsMs = resetRequestsMs,
        remainingTokens = remainingTokens,
        limitTokens = limitTokens,
        resetTokensMs = resetTokensMs,
        retryAfterMs = retryAfterMs,
    )
    return info.takeUnless { it.isEmpty() }
}

/** Extracts structured HTTP status, exposed model header, and quota headers without reading or retaining response bodies. */
fun Response.extractResponseMetadata(
    nowMs: Long = System.currentTimeMillis(),
    actualModel: String? = null,
): ProviderResponseMetadata {
    val headerModel = header("x-openrouter-model")
        ?: header("x-model")
        ?: header("openai-model")
    return ProviderResponseMetadata(
        httpStatus = code,
        actualModel = sanitizeActualModel(actualModel) ?: sanitizeActualModel(headerModel),
        rateLimit = parseRateLimitInfo(headers, nowMs),
    )
}
