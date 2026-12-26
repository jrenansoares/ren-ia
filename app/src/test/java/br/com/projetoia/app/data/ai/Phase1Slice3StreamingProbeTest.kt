package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.Settings
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.*
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.*
import org.junit.Test

class Phase1Slice3StreamingProbeTest {
    @Test
    fun chatProbeUsesSingleStreamingCallMaxTokens16ShortPromptAndStopsAtFirstMeaningfulToken() = runBlocking {
        val model = Model(modelId = "chat-only-model", chatSupported = true, contextLength = null)
        val provider = ProviderSetting.OpenAI(baseUrl = "https://example.test/v1", apiKey = "sk-test", models = listOf(model))
        var streamCalls = 0
        var generateCalls = 0
        var consumedTailToken = false
        var fakeClockMs = 0L

        val fake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = listOf(model)
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                generateCalls++
                error("tool probe must not run for non-programming candidate")
            }
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                streamCalls++
                assertEquals(CHAT_PROBE_MAX_TOKENS, params.maxTokens)
                assertEquals(16, params.maxTokens)
                assertTrue(params.tools.isEmpty())
                assertTrue(messages.single().toText().length <= 32)

                fakeClockMs = 40L
                emit(StreamChunk.ResponseMetadata(ProviderResponseMetadata(
                    httpStatus = 200,
                    actualModel = "chat-only-model-2026",
                    rateLimit = RateLimitInfo(remainingRequests = 19, limitRequests = 20),
                )))
                fakeClockMs = 90L
                emit(StreamChunk.TextDelta("t1", "   "))
                fakeClockMs = 180L
                emit(StreamChunk.TextDelta("t1", "OK"))
                // Stream must be cancelled immediately upon receiving "OK"; this line must never execute.
                fakeClockMs = 500L
                emit(StreamChunk.TextDelta("t1", " extra tail tokens"))
                consumedTailToken = true
            }
        }

        val probe = ModelProbe(
            resolve = { fake },
            now = { 10_000L },
            clockNanos = { fakeClockMs * 1_000_000L },
        )
        val check = probe.check(provider, model)

        assertEquals(12_000L, CHAT_PROBE_TIMEOUT_MS)
        assertEquals(1, streamCalls)
        assertEquals(0, generateCalls)
        assertFalse("Stream should stop immediately on first meaningful token", consumedTailToken)
        assertEquals(ModelCheckStatus.OK, check.status)
        assertEquals(180L, check.meaningfulTtftMs)
        assertEquals(180L, check.durationMs)
        assertEquals("chat-only-model-2026", check.actualModel)
        assertEquals(19L, check.rateLimit?.remainingRequests)
        assertFalse(check.toolsVerified)
        assertNull(check.toolStatus)
    }

    @Test
    fun reasoningWithoutTextIsInconclusiveAndNeverPunishesHealth() = runBlocking {
        val model = Model(modelId = "reasoning/model", chatSupported = true, contextLength = 65_536)
        val provider = ProviderSetting.OpenAI(baseUrl = "https://example.test/v1", apiKey = "sk-reason", models = listOf(model))
        var toolCalls = 0
        var fakeClockMs = 0L

        val fake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = listOf(model)
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                toolCalls++
                error("tool probe must not run when chat probe is inconclusive")
            }
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                fakeClockMs = 110L
                emit(StreamChunk.ReasoningDelta("r1", "Let me think through this carefully..."))
                fakeClockMs = 240L
                emit(StreamChunk.Finish(finishReason = "length"))
            }
        }

        val check = ModelProbe({ fake }, now = { 20_000L }, clockNanos = { fakeClockMs * 1_000_000L })
            .check(provider, model)

        assertEquals(ModelCheckStatus.INCONCLUSIVE, check.status)
        assertEquals(110L, check.reasoningTtftMs)
        assertNull(check.meaningfulTtftMs)
        assertEquals(0, toolCalls)
        assertNull("Inconclusive check must not produce a health/telemetry penalty observation", probeObservationOrNull(check))

        // Existing healthy telemetry and routeHealth must remain completely unpunished.
        val cred = provider.resolvedCredentials().single()
        val route = FreeRoute(cred.provider, model, credentialId = cred.credentialId)
        val healthyBefore = Settings(providers = listOf(provider)).recordRouteObservation(
            route,
            RouteObservation(succeeded = true, durationMs = 200, meaningfulTtftMs = 150, totalLatencyMs = 200),
            now = 10_000L,
        )
        var after = healthyBefore.recordModelCheck(check)
        probeObservationOrNull(check)?.let { obs ->
            after = after.recordRouteObservation(route, obs, now = check.checkedAt)
        }
        val healthAfter = after.routeHealth(cred.provider, model)!!
        assertEquals(1, healthAfter.successes)
        assertEquals(0, healthAfter.failures)
        assertEquals(0, healthAfter.consecutiveFailures)
        assertEquals(10_000L, healthAfter.cooldownUntil)
        val statsAfter = after.routeTelemetry(cred.provider, model, TelemetryMode.CHAT, InputSizeBucket.SHORT)!!
        assertEquals(0.0, statsAfter.decayedFailures, 1e-6)
        assertEquals(1.0, statsAfter.decayedSuccesses, 1e-6)
    }

    @Test
    fun reasoningFollowedByTimeoutIsStillInconclusiveWhileSilentTimeoutIsTimeout() = runBlocking {
        val model = Model(modelId = "slow/model", chatSupported = true)
        val provider = ProviderSetting.OpenAI(baseUrl = "https://example.test/v1", apiKey = "sk-slow", models = listOf(model))

        val reasoningTimeoutFake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = error("unused")
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                emit(StreamChunk.ReasoningDelta("r1", "still thinking"))
                delay(5_000L)
            }
        }
        val inconclusive = ModelProbe({ reasoningTimeoutFake }, timeoutMs = 80L).check(provider, model)
        assertEquals(ModelCheckStatus.INCONCLUSIVE, inconclusive.status)
        assertNull(probeObservationOrNull(inconclusive))

        val silentTimeoutFake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = error("unused")
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                delay(5_000L)
            }
        }
        val timedOut = ModelProbe({ silentTimeoutFake }, timeoutMs = 80L).check(provider, model)
        assertEquals(ModelCheckStatus.TIMEOUT, timedOut.status)
        assertEquals(FailureClass.TIMEOUT, probeObservationOrNull(timedOut)?.failureClass)
    }

    @Test
    fun toolProbeIsSkippedForPollinationsOpaqueAliasesAndSmallContextModels() = runBlocking {
        val pollinations = ProviderSetting.OpenAI(baseUrl = "https://text.pollinations.ai/openai/v1", apiKey = "")
        val pollModel = Model(modelId = "openai-fast", chatSupported = true, contextLength = 128_000)

        val openRouter = ProviderSetting.OpenAI(baseUrl = "https://openrouter.ai/api/v1", apiKey = "sk-or")
        val opaqueAlias = Model(
            modelId = "openrouter/free",
            chatSupported = true,
            contextLength = 128_000,
            pricing = ModelPricing(prompt = "0", completion = "0"),
        )
        val smallContext = Model(
            modelId = "vendor/small-16k:free",
            chatSupported = true,
            contextLength = 16_384,
            pricing = ModelPricing(prompt = "0", completion = "0"),
        )

        var toolCalls = 0
        var streamCalls = 0
        val fake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                toolCalls++
                error("tool probe must not be called")
            }
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                streamCalls++
                emit(StreamChunk.TextDelta("t1", "OK"))
            }
        }

        val probe = ModelProbe({ fake })
        listOf(
            pollinations to pollModel,
            openRouter to opaqueAlias,
            openRouter to smallContext,
        ).forEach { (p, m) ->
            val check = probe.check(p, m)
            assertEquals(ModelCheckStatus.OK, check.status)
            assertFalse(check.toolsVerified)
            assertNull(check.toolStatus)
        }
        assertEquals(3, streamCalls)
        assertEquals(0, toolCalls)
    }

    @Test
    fun streamingProbePreservesQuotaMetadataAndRetryAfterOn429() = runBlocking {
        val model = Model(modelId = "vendor/limited", chatSupported = true)
        val provider = ProviderSetting.OpenAI(baseUrl = "https://example.test/v1", apiKey = "sk-test", models = listOf(model))
        val fake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = error("unused")
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                throw ProviderHttpException(
                    statusCode = 429,
                    retryAfterMs = 75_000L,
                    metadata = ProviderResponseMetadata(
                        httpStatus = 429,
                        rateLimit = RateLimitInfo(remainingRequests = 0, limitRequests = 30, retryAfterMs = 75_000L),
                    ),
                )
            }
        }

        val check = ModelProbe({ fake }, now = { 50_000L }).check(provider, model)
        assertEquals(ModelCheckStatus.QUOTA, check.status)
        assertEquals(429, check.httpStatus)
        assertEquals(75_000L, check.retryAfterMs)
        assertEquals(0L, check.rateLimit?.remainingRequests)

        val obs = probeObservationOrNull(check)!!
        assertFalse(obs.succeeded)
        assertEquals(FailureClass.RATE_LIMIT, obs.failureClass)
        assertEquals(75_000L, obs.retryAfterMs)
        assertEquals(0L, obs.responseMetadata?.rateLimit?.remainingRequests)
    }
}
