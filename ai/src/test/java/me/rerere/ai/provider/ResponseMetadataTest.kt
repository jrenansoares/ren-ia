package me.rerere.ai.provider

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import okhttp3.Headers.Companion.headersOf
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class ResponseMetadataTest {
    @Test
    fun parsesOpenAiAndGroqRateLimitHeaders() {
        val headers = headersOf(
            "x-ratelimit-limit-requests", "30",
            "x-ratelimit-remaining-requests", "27",
            "x-ratelimit-reset-requests", "1m30s",
            "x-ratelimit-limit-tokens", "6000",
            "x-ratelimit-remaining-tokens", "4800",
            "x-ratelimit-reset-tokens", "500ms",
        )
        val info = parseRateLimitInfo(headers, nowMs = 1_000_000L)
        assertNotNull(info)
        assertEquals(30L, info!!.limitRequests)
        assertEquals(27L, info.remainingRequests)
        assertEquals(90_000L, info.resetRequestsMs)
        assertEquals(6_000L, info.limitTokens)
        assertEquals(4_800L, info.remainingTokens)
        assertEquals(500L, info.resetTokensMs)
        assertNull(info.retryAfterMs)
    }

    @Test
    fun parsesOpenRouterEpochMsAndAnthropicIso8601Headers() {
        val now = 1_700_000_000_000L
        val openRouterHeaders = headersOf(
            "X-RateLimit-Limit", "50",
            "X-RateLimit-Remaining", "12",
            "X-RateLimit-Reset", "${now + 45_000L}",
        )
        val orInfo = parseRateLimitInfo(openRouterHeaders, nowMs = now)!!
        assertEquals(50L, orInfo.limitRequests)
        assertEquals(12L, orInfo.remainingRequests)
        assertEquals(45_000L, orInfo.resetRequestsMs)

        val anthropicHeaders = headersOf(
            "anthropic-ratelimit-requests-limit", "100",
            "anthropic-ratelimit-requests-remaining", "80",
            "anthropic-ratelimit-requests-reset", "2026-12-26T06:01:00Z",
            "anthropic-ratelimit-input-tokens-remaining", "10000",
            "anthropic-ratelimit-output-tokens-remaining", "2500",
            "retry-after-ms", "1750",
        )
        val anthNow = java.time.Instant.parse("2026-12-26T06:00:00Z").toEpochMilli()
        val anthInfo = parseRateLimitInfo(anthropicHeaders, nowMs = anthNow)!!
        assertEquals(100L, anthInfo.limitRequests)
        assertEquals(80L, anthInfo.remainingRequests)
        assertEquals(60_000L, anthInfo.resetRequestsMs)
        assertEquals(2_500L, anthInfo.remainingTokens)
        assertEquals(1_750L, anthInfo.retryAfterMs)
    }

    @Test
    fun httpErrorMetadataPreservesQuotaWithoutRetainingRawBody() {
        val response = Response.Builder()
            .request(Request.Builder().url("https://example.test/v1/chat/completions").build())
            .protocol(Protocol.HTTP_1_1)
            .code(429)
            .message("Too Many Requests")
            .header("Retry-After", "45")
            .header("x-ratelimit-remaining-requests", "0")
            .header("x-ratelimit-limit-requests", "20")
            .body("{\"error\":\"secret raw upstream body sk-live-12345\"}".toResponseBody("application/json".toMediaType()))
            .build()

        val error = response.providerHttpException(nowMs = 10_000L)
        assertEquals(429, error.statusCode)
        assertEquals(45_000L, error.retryAfterMs)
        assertEquals(429, error.metadata?.httpStatus)
        assertEquals(0L, error.metadata?.rateLimit?.remainingRequests)
        assertEquals(20L, error.metadata?.rateLimit?.limitRequests)
        assertFalse(error.message.orEmpty().contains("secret"))
        assertFalse(error.message.orEmpty().contains("sk-live"))
    }

    @Test
    fun chatCompletionsGenerateAndStreamExposeActualModelAndQuotaMetadataWithoutRawBody() = runBlocking {
        val completionJson = """
            {
              "id": "chatcmpl-1",
              "model": "qwen/qwen3-coder-480b",
              "choices": [
                {
                  "index": 0,
                  "message": {"role": "assistant", "content": "ok"},
                  "finish_reason": "stop"
                }
              ]
            }
        """.trimIndent()
        val sseBody = """
            data: {"id":"chatcmpl-2","model":"deepseek/deepseek-r1-0528","choices":[{"index":0,"delta":{"content":"hi"}}]}

            data: [DONE]

        """.trimIndent()

        var streamMode = false
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("x-ratelimit-limit-requests", "50")
                .header("x-ratelimit-remaining-requests", "42")
                .header("x-ratelimit-reset-requests", "30s")
                .body(
                    if (streamMode) sseBody.toResponseBody("text/event-stream".toMediaType())
                    else completionJson.toResponseBody("application/json".toMediaType())
                )
                .build()
        }.build()

        val api = ChatCompletionsAPI(client, KeyRoulette.default())
        val model = Model(modelId = "openrouter/free", chatSupported = true)
        val setting = ProviderSetting.OpenAI(baseUrl = "https://openrouter.ai/api/v1", apiKey = "fake-test-key", models = listOf(model))

        val genResult = api.generateText(setting, listOf(UIMessage.user("hi")), TextGenerationParams(model))
        assertEquals("qwen/qwen3-coder-480b", genResult.metadata?.actualModel)
        assertEquals(200, genResult.metadata?.httpStatus)
        assertEquals(42L, genResult.metadata?.rateLimit?.remainingRequests)
        assertEquals(50L, genResult.metadata?.rateLimit?.limitRequests)

        streamMode = true
        val chunks = api.streamText(setting, listOf(UIMessage.user("hi")), TextGenerationParams(model)).toList()
        val metaChunk = chunks.filterIsInstance<StreamChunk.ResponseMetadata>().single()
        assertEquals(200, metaChunk.metadata.httpStatus)
        assertEquals(42L, metaChunk.metadata.rateLimit?.remainingRequests)
        val finishChunk = chunks.filterIsInstance<StreamChunk.Finish>().single()
        assertEquals("deepseek/deepseek-r1-0528", finishChunk.model)

        // ResponseMetadata chunk must be safely ignored by StreamChunkHandler without adding message parts.
        val handler = StreamChunkHandler(model)
        val handled = handler.handle(listOf(UIMessage.user("hi")), metaChunk)
        assertTrue(handled.last().parts.isEmpty())
    }
}
