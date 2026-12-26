package me.rerere.ai.provider

import okhttp3.Response
import java.io.IOException

/** Structured status and quota metadata without keeping upstream bodies, prompts or credentials in the exception. */
class ProviderHttpException(
    val statusCode: Int,
    val retryAfterMs: Long? = null,
    val metadata: ProviderResponseMetadata? = null,
) : IOException("Provider HTTP $statusCode")

fun Response.providerHttpException(nowMs: Long = System.currentTimeMillis()): ProviderHttpException {
    val responseMeta = extractResponseMetadata(nowMs = nowMs)
    val delay = responseMeta.rateLimit?.retryAfterMs
    body?.close()
    return ProviderHttpException(code, delay, responseMeta)
}
