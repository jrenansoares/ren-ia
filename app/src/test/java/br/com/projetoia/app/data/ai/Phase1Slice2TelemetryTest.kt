package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.normalized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderResponseMetadata
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessageAnnotation
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.sqrt

class Phase1Slice2TelemetryTest {
    private val model = Model(modelId = "test/model", chatSupported = true)
    private val provider = ProviderSetting.OpenAI(
        name = "TestProvider",
        baseUrl = "https://example.test/v1",
        apiKey = "sk-secret-telemetry-key",
        models = listOf(model),
    )

    @Test
    fun halfLifeIsSevenDaysForChatAndFourteenDaysForProgramming() {
        val cred = provider.resolvedCredentials().single()
        val route = FreeRoute(cred.provider, model, credentialId = cred.credentialId)
        val t0 = 1_000_000_000L
        var settings = Settings(providers = listOf(provider))

        settings = settings.recordRouteObservation(
            route,
            RouteObservation(
                succeeded = true,
                durationMs = 400,
                meaningfulTtftMs = 200,
                totalLatencyMs = 400,
                mode = TelemetryMode.CHAT,
                inputBucket = InputSizeBucket.SHORT,
            ),
            now = t0,
        )
        settings = settings.recordRouteObservation(
            route,
            RouteObservation(
                succeeded = true,
                durationMs = 800,
                meaningfulTtftMs = 500,
                totalLatencyMs = 800,
                mode = TelemetryMode.PROGRAMMING,
                inputBucket = InputSizeBucket.LONG,
            ),
            now = t0,
        )

        val chatStats = settings.routeTelemetry(cred.provider, model, TelemetryMode.CHAT, InputSizeBucket.SHORT)!!
        val progStats = settings.routeTelemetry(cred.provider, model, TelemetryMode.PROGRAMMING, InputSizeBucket.LONG)!!

        // At +7 days: chat weight halves (0.5); programming weight decays by 2^(-0.5) ≈ 0.7071.
        val after7d = t0 + CHAT_TELEMETRY_HALF_LIFE_MS
        assertEquals(0.5, chatStats.decayedAt(after7d).decayedSuccesses, 1e-6)
        assertEquals(0.5, chatStats.decayedAt(after7d).ttftWeight, 1e-6)
        assertEquals(1.0 / sqrt(2.0), progStats.decayedAt(after7d).decayedSuccesses, 1e-6)

        // At +14 days: chat is 0.25; programming halves to 0.5.
        val after14d = t0 + PROGRAMMING_TELEMETRY_HALF_LIFE_MS
        assertEquals(0.25, chatStats.decayedAt(after14d).decayedSuccesses, 1e-6)
        assertEquals(0.5, progStats.decayedAt(after14d).decayedSuccesses, 1e-6)
    }

    @Test
    fun telemetryIsIsolatedByCredentialModeAndInputBucket() {
        val multiKey = provider.copy(apiKey = "sk-key-a\nsk-key-b")
        val creds = multiKey.resolvedCredentials()
        val routeA = FreeRoute(creds[0].provider, model, credentialId = creds[0].credentialId)
        val routeB = FreeRoute(creds[1].provider, model, credentialId = creds[1].credentialId)

        var settings = Settings(providers = listOf(multiKey))
        settings = settings.recordRouteObservation(
            routeA,
            RouteObservation(succeeded = true, durationMs = 300, meaningfulTtftMs = 150, totalLatencyMs = 300, mode = TelemetryMode.CHAT, inputBucket = InputSizeBucket.SHORT),
            now = 1_000L,
        )
        settings = settings.recordRouteObservation(
            routeA,
            RouteObservation(succeeded = true, durationMs = 2000, meaningfulTtftMs = 1200, totalLatencyMs = 2000, mode = TelemetryMode.CHAT, inputBucket = InputSizeBucket.MEDIUM),
            now = 1_000L,
        )
        settings = settings.recordRouteObservation(
            routeB,
            RouteObservation(succeeded = true, durationMs = 900, meaningfulTtftMs = 600, totalLatencyMs = 900, mode = TelemetryMode.CHAT, inputBucket = InputSizeBucket.SHORT),
            now = 1_000L,
        )

        assertEquals(150.0, settings.routeTelemetry(creds[0].provider, model, TelemetryMode.CHAT, InputSizeBucket.SHORT)!!.ttftMeanMs, 1e-6)
        assertEquals(1200.0, settings.routeTelemetry(creds[0].provider, model, TelemetryMode.CHAT, InputSizeBucket.MEDIUM)!!.ttftMeanMs, 1e-6)
        assertEquals(600.0, settings.routeTelemetry(creds[1].provider, model, TelemetryMode.CHAT, InputSizeBucket.SHORT)!!.ttftMeanMs, 1e-6)
        assertNull(settings.routeTelemetry(creds[1].provider, model, TelemetryMode.PROGRAMMING, InputSizeBucket.SHORT))
    }

    @Test
    fun streamTtftIgnoresMetadataWhitespaceAndReasoningWhileTrackingAllMetrics() = runBlocking {
        val cred = provider.resolvedCredentials().single()
        val route = FreeRoute(cred.provider, model, credentialId = cred.credentialId)
        var fakeClockMs = 0L
        val observations = mutableListOf<RouteObservation>()

        val fakeProvider = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = error("unused")
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow {
                fakeClockMs = 50L
                emit(StreamChunk.ResponseMetadata(ProviderResponseMetadata(httpStatus = 200)))
                fakeClockMs = 80L
                emit(StreamChunk.Annotations(listOf(UIMessageAnnotation.UrlCitation("doc", "https://example.test"))))
                fakeClockMs = 120L
                emit(StreamChunk.Usage(TokenUsage(promptTokens = 100, completionTokens = 0, totalTokens = 100)))
                fakeClockMs = 200L
                emit(StreamChunk.ReasoningStart("r1"))
                fakeClockMs = 250L
                emit(StreamChunk.ReasoningDelta("r1", "thinking step"))
                fakeClockMs = 350L
                emit(StreamChunk.ReasoningEnd("r1"))
                fakeClockMs = 400L
                emit(StreamChunk.TextStart("t1"))
                fakeClockMs = 450L
                emit(StreamChunk.TextDelta("t1", "   \n"))
                fakeClockMs = 700L
                emit(StreamChunk.TextDelta("t1", "Answer"))
                fakeClockMs = 1_700L
                emit(StreamChunk.TextDelta("t1", " complete"))
                emit(StreamChunk.Usage(TokenUsage(promptTokens = 100, completionTokens = 50, totalTokens = 150)))
                emit(StreamChunk.Finish(finishReason = "stop", model = "test/model-v2"))
            }
        }

        val router = FreeRoutingProvider(
            resolve = { fakeProvider },
            candidates = listOf(route),
            status = MutableStateFlow(null),
            observe = { _, obs -> observations += obs },
            mode = TelemetryMode.CHAT,
            clockNanos = { fakeClockMs * 1_000_000L },
        )

        val userPrompt = "This is a confidential prompt about my private repo"
        router.streamText(cred.provider, listOf(UIMessage.user(userPrompt)), TextGenerationParams(model)).toList()

        val obs = observations.single()
        assertTrue(obs.succeeded)
        assertEquals(700L, obs.meaningfulTtftMs)
        assertEquals(250L, obs.reasoningTtftMs)
        assertEquals(1_700L, obs.totalLatencyMs)
        assertEquals(50, obs.completionTokens)
        // 50 tokens over (1700 - 700) = 1000ms => 50 tok/s
        assertEquals(50.0, obs.outputTokensPerSecond!!, 1e-6)
        assertEquals(InputSizeBucket.SHORT, obs.inputBucket)

        val updated = Settings(providers = listOf(provider)).recordRouteObservation(route, obs, now = 5_000L)
        val stats = updated.routeTelemetry(cred.provider, model, TelemetryMode.CHAT, InputSizeBucket.SHORT)!!
        assertEquals(700.0, stats.ttftMeanMs, 1e-6)
        assertEquals(250.0, stats.reasoningTtftMeanMs, 1e-6)
        assertEquals(1_700.0, stats.totalLatencyMeanMs, 1e-6)
        assertEquals(50.0, stats.outputSpeedMeanTps, 1e-6)
        assertNotNull(stats.estimatedTtftP75Ms(5_000L))

        val encoded = Json.encodeToString(updated.freeRouter)
        assertFalse(encoded.contains("confidential"))
        assertFalse(encoded.contains("sk-secret-telemetry-key"))
    }

    @Test
    fun legacyHealthMigratesWithLowWeightAndResponseMsNeverBecomesTtft() {
        val legacyModel = Model(modelId = "legacy/model", chatSupported = true, contextLength = 1_000_000)
        val legacyProvider = ProviderSetting.OpenAI(
            name = "Legacy",
            baseUrl = "https://legacy.test/v1",
            apiKey = "sk-legacy-only-one",
            models = listOf(legacyModel),
        )
        val legacyHealth = ModelRouteHealth(
            providerId = legacyProvider.id,
            modelId = legacyModel.id,
            fingerprint = legacyModelCheckFingerprint(legacyProvider, legacyModel),
            successes = 40,
            failures = 10,
            responseMs = 350L,
            updatedAt = 10_000L,
            credentialId = "",
        )
        val settings = Settings(
            providers = listOf(legacyProvider),
            freeRouter = FreeRouterSettings(
                routeHealth = listOf(legacyHealth),
                legacyHealthTelemetryMigrated = false,
            ),
        )

        val normalized = settings.normalized()
        assertTrue(normalized.freeRouter.legacyHealthTelemetryMigrated)
        val normProvider = normalized.providers.first { it.id == legacyProvider.id }
        val normModel = normProvider.models.single()
        val cred = normProvider.resolvedCredentials().single()
        val stats = normalized.routeTelemetry(cred.provider, normModel, TelemetryMode.CHAT, InputSizeBucket.SHORT)
        assertNotNull(stats)
        assertTrue(stats!!.migratedFromLegacy)
        // Total migrated weight is capped at LEGACY_HEALTH_MAX_MIGRATED_WEIGHT (1.5), preserving 80/20 ratio.
        assertEquals(1.5, stats.decayedSuccesses + stats.decayedFailures, 1e-6)
        assertEquals(1.2, stats.decayedSuccesses, 1e-6)
        assertEquals(0.3, stats.decayedFailures, 1e-6)
        // Legacy responseMs MUST NEVER become TTFT.
        assertEquals(0.0, stats.ttftWeight, 1e-6)
        assertEquals(0.0, stats.ttftMeanMs, 1e-6)
        assertNull(stats.estimatedTtftP75Ms(10_000L))
    }

    @Test
    fun emptyResponsesAreSemanticFailuresInStreamingAndNonStreaming() = runBlocking {
        val cred = provider.resolvedCredentials().single()
        val emptyRoute = FreeRoute(cred.provider, model, credentialId = cred.credentialId)
        val backupModel = Model(modelId = "backup/model", chatSupported = true)
        val backupProvider = ProviderSetting.OpenAI(name = "Backup", baseUrl = "https://backup.test/v1", apiKey = "sk-backup", models = listOf(backupModel))
        val backupCred = backupProvider.resolvedCredentials().single()
        val backupRoute = FreeRoute(backupCred.provider, backupModel, credentialId = backupCred.credentialId)

        val observedStream = mutableListOf<RouteObservation>()
        val streamRouter = FreeRoutingProvider(
            resolve = { setting ->
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) =
                        if (setting.id == emptyRoute.provider.id) {
                            // Reasoning only, no actual answer => empty output!
                            TextGenerationResult("id1", model.modelId, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Reasoning("hmm"))))
                        } else {
                            TextGenerationResult("id2", backupModel.modelId, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("real reply"))))
                        }
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow {
                        if (setting.id == emptyRoute.provider.id) {
                            emit(StreamChunk.ResponseMetadata(ProviderResponseMetadata(httpStatus = 200)))
                            emit(StreamChunk.Finish(finishReason = "stop"))
                        } else {
                            emit(StreamChunk.TextDelta("t1", "real stream"))
                            emit(StreamChunk.Finish(finishReason = "stop"))
                        }
                    }
                }
            },
            candidates = listOf(emptyRoute, backupRoute),
            status = MutableStateFlow(null),
            observe = { _, obs -> observedStream += obs },
        )

        val chunks = streamRouter.streamText(cred.provider, listOf(UIMessage.user("hi")), TextGenerationParams(model)).toList()
        assertEquals(backupModel.id, streamRouter.activeModelId)
        assertTrue(chunks.any { it is StreamChunk.TextDelta && it.text == "real stream" })
        assertEquals(2, observedStream.size)
        assertFalse(observedStream[0].succeeded)
        assertEquals(FailureClass.EMPTY_OUTPUT, observedStream[0].failureClass)
        assertTrue(observedStream[0].emptyOutput)
        assertNull(observedStream[0].meaningfulTtftMs)

        // generateText reasoning-only response also treated as EMPTY_OUTPUT and fails over.
        val observedGen = mutableListOf<RouteObservation>()
        val genRouter = FreeRoutingProvider(
            resolve = { setting ->
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = error("unused")
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow {
                        if (setting.id == emptyRoute.provider.id) {
                            emit(StreamChunk.ReasoningDelta("r1", "only thought"))
                            emit(StreamChunk.Finish(finishReason = "stop"))
                        } else {
                            emit(StreamChunk.TextDelta("t1", "ok"))
                            emit(StreamChunk.Finish(finishReason = "stop"))
                        }
                    }
                }
            },
            candidates = listOf(emptyRoute, backupRoute),
            status = MutableStateFlow(null),
            observe = { _, obs -> observedGen += obs },
        )
        val genResult = genRouter.generateText(cred.provider, listOf(UIMessage.user("hi")), TextGenerationParams(model))
        assertEquals("ok", genResult.message.toText())
        assertEquals(2, observedGen.size)
        assertFalse(observedGen[0].succeeded)
        assertEquals(FailureClass.EMPTY_OUTPUT, observedGen[0].failureClass)
        // generateText collects the upstream stream, so its TTFT is measured, not invented.
        assertTrue(observedGen[1].succeeded)
        assertTrue(observedGen[1].meaningfulTtftMs != null)

        // Persisting an empty output observation increments empty failures and never successes.
        val persisted = Settings(providers = listOf(provider)).recordRouteObservation(
            emptyRoute,
            RouteObservation(succeeded = true, durationMs = 200, emptyOutput = true),
            now = 2_000L,
        )
        val stats = persisted.routeTelemetry(cred.provider, model, TelemetryMode.CHAT, InputSizeBucket.SHORT)!!
        assertEquals(0.0, stats.decayedSuccesses, 1e-6)
        assertEquals(1.0, stats.decayedFailures, 1e-6)
        assertEquals(1.0, stats.decayedEmptyFailures, 1e-6)
        assertEquals(0.0, stats.ttftWeight, 1e-6)
        assertEquals(FailureClass.EMPTY_OUTPUT, persisted.routeHealth(cred.provider, model)?.lastFailureClass)
    }

    @Test
    fun inputSizeBucketingCoversShortMediumAndLongRanges() {
        assertEquals(InputSizeBucket.SHORT, inputSizeBucketForMessages(listOf(UIMessage.user("hello"))))
        assertEquals(InputSizeBucket.MEDIUM, inputSizeBucketForMessages(listOf(UIMessage.user("x".repeat(8_000)))))
        assertEquals(InputSizeBucket.LONG, inputSizeBucketForMessages(listOf(UIMessage.user("x".repeat(40_000)))))
    }
}
