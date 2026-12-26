package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelPricing
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderHttpException
import me.rerere.ai.provider.ProviderResponseMetadata
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.RateLimitInfo
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic Gate suite for Phase 2 (chat ranking, failover, and short UI selection reason).
 */
class Phase2GateTest {
    private fun setupProviders(
        providers: List<ProviderSetting>,
        approvedIds: List<kotlin.uuid.Uuid> = providers.flatMap { it.models }.map { it.id },
        now: Long = 100_000L,
    ): Settings {
        var settings = Settings(
            providers = providers,
            freeRouter = FreeRouterSettings(
                enabled = true,
                approvedModelIds = approvedIds,
                selectionMode = ModelSelectionMode.AUTO,
            ),
        )
        providers.forEach { provider ->
            settings = settings.grantConsent(provider, provider.models, setOf(ConsentScope.PROBE, ConsentScope.CHAT))
            provider.resolvedCredentials().forEach { cred ->
                provider.models.forEach { model ->
                    settings = settings.recordModelCheck(
                        ModelCheck(
                            providerId = provider.id,
                            modelId = model.id,
                            fingerprint = modelCheckFingerprint(cred.provider, model),
                            checkedAt = now,
                            durationMs = 90L,
                            status = ModelCheckStatus.OK,
                            toolsVerified = ModelAbility.TOOL in model.abilities,
                            credentialId = cred.credentialId,
                        ),
                    )
                }
            }
        }
        return settings
    }

    private fun Settings.recordTtft(
        provider: ProviderSetting,
        model: Model,
        samplesMs: List<Long>,
        now: Long,
    ): Settings {
        val cred = provider.resolvedCredentials().single()
        val route = FreeRoute(cred.provider, model, credentialId = cred.credentialId)
        var s = this
        samplesMs.forEachIndexed { idx, ttft ->
            s = s.recordRouteObservation(
                route,
                RouteObservation(
                    succeeded = true,
                    durationMs = ttft,
                    meaningfulTtftMs = ttft,
                    totalLatencyMs = ttft + 250L,
                    mode = TelemetryMode.CHAT,
                    inputBucket = InputSizeBucket.SHORT,
                ),
                now = now + idx * 1_000L,
            )
        }
        return s
    }

    @Test
    fun gateEndToEndChatRankingComplexityFloorHysteresisExplorationAndShortReason() = runBlocking {
        val now = 1_000_000L
        val fastWeak = Model(modelId = "meta-llama/llama-3.1-8b-instant", displayName = "Fast 8B", chatSupported = true)
        val fastStrong = Model(modelId = "meta-llama/llama-3.3-70b-instruct", displayName = "Fast 70B", chatSupported = true)
        val slowStrong = Model(modelId = "deepseek/deepseek-r1", displayName = "DeepSeek R1", chatSupported = true)
        val paidBlocked = Model(
            modelId = "openai/gpt-5",
            displayName = "Paid GPT-5",
            chatSupported = true,
            pricing = ModelPricing(prompt = "0.005", completion = "0.015"),
        )
        val pFast = ProviderSetting.OpenAI(name = "Groq", baseUrl = "https://api.groq.com/openai/v1", apiKey = "fake-groq-secret", models = listOf(fastWeak, fastStrong))
        val pDeep = ProviderSetting.OpenAI(name = "DeepSeek", baseUrl = "https://api.deepseek.com/v1", apiKey = "fake-ds-secret", models = listOf(slowStrong))
        val pPaid = ProviderSetting.OpenAI(name = "PaidProv", baseUrl = "https://paid.test/v1", apiKey = "fake-paid-secret", models = listOf(paidBlocked))

        var settings = setupProviders(listOf(pFast, pDeep, pPaid), now = now)
            .recordTtft(pFast, fastWeak, listOf(180L, 190L, 185L, 195L), now = now)
            .recordTtft(pFast, fastStrong, listOf(420L, 440L, 430L, 435L), now = now)
            .recordTtft(pDeep, slowStrong, listOf(2_600L, 2_800L, 2_700L, 2_750L), now = now)

        // 1. Hard filter blocks paid model with explicit readable reason.
        val simpleDecision = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "Oi!",
                selectionMode = ModelSelectionMode.AUTO,
                isNewConversation = true,
                now = now + 20_000L,
                explorationRoll = 0.5,
            ),
        )
        assertTrue(simpleDecision.blocked.any { it.model.id == paidBlocked.id && it.reason == RouteBlockReason.PAID_OR_UNREADABLE_PRICE })
        assertEquals(fastWeak.id, simpleDecision.selected!!.route.model.id)
        assertEquals(AutoSelectionReason.FASTEST_MEASURED, simpleDecision.selected!!.reason)

        // 2. Complex request: fast weak (prior 50 < floor 70) cannot win; strong route wins.
        val complexDecision = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "Projete a arquitetura distribuída e corrija o deadlock com análise profunda de concorrência.",
                selectionMode = ModelSelectionMode.AUTO,
                isNewConversation = true,
                now = now + 20_000L,
                explorationRoll = 0.01, // Even with roll < 0.05, complex request NEVER explores.
            ),
        )
        assertFalse(complexDecision.explorationApplied)
        assertTrue(complexDecision.selected!!.route.model.id in setOf(fastStrong.id, slowStrong.id))
        assertTrue(complexDecision.selected!!.breakdown.meetsQualityFloor)
        assertEquals(AutoSelectionReason.BEST_FOR_COMPLEX, complexDecision.selected!!.reason)

        // 3. Quota pressure pushes fastStrong down in favor of unpressured peer on complex task.
        val fastCred = pFast.resolvedCredentials().single()
        settings = settings.recordRouteObservation(
            FreeRoute(fastCred.provider, fastStrong, credentialId = fastCred.credentialId),
            RouteObservation(
                succeeded = true,
                durationMs = 430L,
                meaningfulTtftMs = 430L,
                responseMetadata = ProviderResponseMetadata(
                    httpStatus = 200,
                    rateLimit = RateLimitInfo(remainingRequests = 1L, limitRequests = 100L, resetRequestsMs = 300_000L),
                ),
            ),
            now = now + 25_000L,
        )
        val afterPressure = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "Projete a arquitetura distribuída e corrija o deadlock com análise profunda.",
                selectionMode = ModelSelectionMode.AUTO,
                isNewConversation = true,
                now = now + 30_000L,
                explorationRoll = 0.9,
            ),
        )
        assertEquals(slowStrong.id, afterPressure.selected!!.route.model.id)

        // 4. Live FreeRoutingProvider exposes short reason on primary and switches to FALLBACK_AFTER_FAILURE on failover.
        val status = MutableStateFlow<String?>(null)
        val router = FreeRoutingProvider(
            resolve = { setting ->
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = error("unused")
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow<StreamChunk> {
                        if (setting.id == pDeep.id) {
                            emit(StreamChunk.ReasoningDelta("r", "aborted thought"))
                            throw ProviderHttpException(429)
                        }
                        emit(StreamChunk.TextDelta("t", "final answer"))
                        emit(StreamChunk.Finish(finishReason = "stop"))
                    }
                }
            },
            candidates = afterPressure.routes,
            status = status,
        )
        val chunks = router.streamText(pDeep, listOf(UIMessage.user("arquitetura")), TextGenerationParams(slowStrong)).toList()
        assertFalse(chunks.any { it is StreamChunk.ReasoningDelta })
        assertEquals("final answer", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        assertEquals(AutoSelectionReason.FALLBACK_AFTER_FAILURE, router.activeSelectionReason)
        assertNotNull(status.value)
        assertTrue(status.value!!.contains(AutoSelectionReason.FALLBACK_AFTER_FAILURE.shortFallbackLabel()))

        // 5. Persisted FreeRouterSettings never leaks API keys or user prompts.
        val serialized = Json.encodeToString(settings.freeRouter)
        assertFalse(serialized.contains("fake-groq-secret"))
        assertFalse(serialized.contains("fake-ds-secret"))
        assertFalse(serialized.contains("fake-paid-secret"))
        assertFalse(serialized.contains("deadlock"))
    }

    @Test
    fun gateFailoverCoversDeadlineDiversificationEmptyAndInvalidToolRejection() = runBlocking {
        val tool = Tool(
            name = "lookup",
            description = "Lookup",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject { putJsonObject("id") { put("type", "string") } },
                    required = listOf("id"),
                )
            },
            execute = { emptyList() },
        )
        val provA = ProviderSetting.OpenAI(name = "ProvA", baseUrl = "https://a.test/v1", apiKey = "ka")
        val provB = ProviderSetting.OpenAI(name = "ProvB", baseUrl = "https://b.test/v1", apiKey = "kb")
        val provC = ProviderSetting.OpenAI(name = "ProvC", baseUrl = "https://c.test/v1", apiKey = "kc")
        val provD = ProviderSetting.OpenAI(name = "ProvD", baseUrl = "https://d.test/v1", apiKey = "kd")

        fun r(p: ProviderSetting, id: String) = FreeRoute(
            provider = p,
            model = Model(modelId = id, chatSupported = true, abilities = listOf(ModelAbility.TOOL)),
            toolsVerified = true,
            credentialId = "cred-${p.id}",
            selectionReason = AutoSelectionReason.FASTEST_MEASURED,
        )

        val candidates = listOf(r(provA, "a1"), r(provA, "a2"), r(provB, "b1"), r(provC, "c1"), r(provD, "d1"))
        val clockNanos = AtomicLong(1_000_000_000L)
        val attempted = mutableListOf<String>()
        val obs = mutableListOf<RouteObservation>()

        val router = FreeRoutingProvider(
            resolve = {
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = error("unused")
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow<StreamChunk> {
                        attempted += params.model.modelId
                        when (params.model.modelId) {
                            "a1" -> {
                                // Empty output (reasoning only) -> replaceable, zero partial leak.
                                clockNanos.addAndGet(2_000L * 1_000_000L)
                                emit(StreamChunk.ReasoningDelta("r", "no answer"))
                                emit(StreamChunk.Finish(finishReason = "stop"))
                            }
                            "b1" -> {
                                // Invalid tool call (missing required "id") -> replaceable, zero partial leak.
                                clockNanos.addAndGet(2_000L * 1_000_000L)
                                emit(StreamChunk.ToolCallStart("tc1", "lookup"))
                                emit(StreamChunk.ToolCallDelta("tc1", inputDelta = "{}"))
                                emit(StreamChunk.ToolCallEnd("tc1"))
                                emit(StreamChunk.Finish(finishReason = "tool_calls"))
                            }
                            else -> {
                                // Diversified 3rd attempt on ProvC succeeds within 10s deadline.
                                clockNanos.addAndGet(1_000L * 1_000_000L)
                                emit(StreamChunk.ToolCallStart("tc2", "lookup"))
                                emit(StreamChunk.ToolCallDelta("tc2", inputDelta = """{"id":"42"}"""))
                                emit(StreamChunk.ToolCallEnd("tc2"))
                                emit(StreamChunk.Finish(finishReason = "tool_calls"))
                            }
                        }
                    }
                }
            },
            candidates = candidates,
            status = MutableStateFlow(null),
            observe = { _, o -> obs += o },
            clockNanos = clockNanos::get,
            totalFailoverDeadlineMs = FAILOVER_TOTAL_DEADLINE_MS,
            maxFailoverAttempts = MAX_FAILOVER_ATTEMPTS,
        )

        val chunks = router.streamText(
            provA,
            listOf(UIMessage.user("lookup 42")),
            TextGenerationParams(candidates.first().model, tools = listOf(tool)),
        ).toList()

        // Diversified a1 (ProvA) -> b1 (ProvB, skipping a2 on ProvA) -> c1 (ProvC); never touched d1.
        assertEquals(listOf("a1", "b1", "c1"), attempted)
        assertFalse(chunks.any { it is StreamChunk.ReasoningDelta })
        assertEquals(listOf("tc2"), chunks.filterIsInstance<StreamChunk.ToolCallStart>().map { it.id })
        assertEquals(3, obs.size)
        assertEquals(FailureClass.EMPTY_OUTPUT, obs[0].failureClass)
        assertFalse(obs[0].succeeded)
        assertEquals(FailureClass.INVALID_TOOL_CALL, obs[1].failureClass)
        assertFalse(obs[1].succeeded)
        assertTrue(obs[2].succeeded)
    }

    @Test
    fun gateAllReasonAndBlockEnumsHaveNonBlankReadableDescriptions() {
        AutoSelectionReason.entries.forEach { reason ->
            assertTrue(reason.shortFallbackLabel(420.0).isNotBlank())
        }
        RouteBlockReason.entries.forEach { reason ->
            assertTrue(reason.readableFallbackDescription().isNotBlank())
        }
        assertTrue(QUALITY_PRIOR_CATALOG_METADATA.version.isNotBlank())
        assertTrue(QUALITY_PRIOR_CATALOG_METADATA.updatedDate.isNotBlank())
        assertTrue(QUALITY_PRIOR_CATALOG_METADATA.source.isNotBlank())
    }
}
