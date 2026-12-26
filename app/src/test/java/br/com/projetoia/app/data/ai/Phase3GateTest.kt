package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.ai.opencode.OpenAiBridgeRequest
import br.com.projetoia.app.data.ai.opencode.OpenCodeConfig
import br.com.projetoia.app.data.ai.opencode.OpenCodeSessionRouter
import br.com.projetoia.app.data.ai.opencode.SessionSwitchReason
import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.normalized
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelPricing
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Deterministic Gate suite for Phase 3 (tool levels, Programming ranking, and OpenCode session/gateway).
 */
class Phase3GateTest {
    @Test
    fun gateEndToEndToolVerificationProgrammingRankingAndOpenCodeSession() = runBlocking {
        val now = 1_800_800_000_000L
        val mStrong = Model(modelId = "qwen/qwen3-coder:free", displayName = "Qwen3 Coder", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192, pricing = ModelPricing("0", "0"))
        val mFastMid = Model(modelId = "google/gemini-2.5-flash:free", displayName = "Gemini Flash", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192, pricing = ModelPricing("0", "0"))
        val mFastWeak = Model(modelId = "meta-llama/llama-3.1-8b-instant:free", displayName = "Fast 8B", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192, pricing = ModelPricing("0", "0"))
        val mLegacyBasic = Model(modelId = "deepseek/deepseek-v3:free", displayName = "Legacy Basic", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192, pricing = ModelPricing("0", "0"))
        val mSmallCtx = Model(modelId = "anthropic/claude-sonnet-4:free", displayName = "TinyCtx Sonnet", chatSupported = true, contextLength = 16_384, maxOutputTokens = 8_192, pricing = ModelPricing("0", "0"))

        val orKey = "sk-or-gate-secret-never-leak"
        val openRouter = ProviderSetting.OpenAI(
            name = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            apiKey = orKey,
            models = listOf(mStrong, mFastMid, mFastWeak, mLegacyBasic, mSmallCtx),
        )
        val cred = openRouter.resolvedCredentials().single()

        // 1. Run real ModelProbe on mStrong and mFastMid -> both pass BASIC + AGENT continuation.
        val token = "gate-token-3"
        val probeFake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                emit(StreamChunk.TextDelta("t", "OK"))
            }
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                return if (messages.size == 1) {
                    val operands = Regex("equal to (\\d+) \\+ (\\d+)").find(messages.single().toText())!!
                    val sum = operands.groupValues[1].toInt() + operands.groupValues[2].toInt()
                    val part = UIMessagePart.Tool(
                        "probe-tc",
                        "connection_probe",
                        """{"token":"$token","sum":$sum,"options":{"mode":"verify","strict":true},"tags":["probe","v2"]}""",
                    )
                    TextGenerationResult("p1", params.model.modelId, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(part)))
                } else {
                    val ack = Regex("ACK:([A-Za-z0-9_-]+)").find(messages.last().toText())!!.value
                    TextGenerationResult("p2", params.model.modelId, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(ack))))
                }
            }
        }
        val probe = ModelProbe({ probeFake }, now = { now }, nonce = { token })
        val strongCheck = probe.check(cred.provider, mStrong)
        val fastMidCheck = probe.check(cred.provider, mFastMid)
        val fastWeakCheck = probe.check(cred.provider, mFastWeak)
        assertEquals(ToolCapabilityLevel.AGENT, strongCheck.toolLevel)
        assertEquals(ToolCapabilityLevel.AGENT, fastMidCheck.toolLevel)
        assertEquals(ToolCapabilityLevel.AGENT, fastWeakCheck.toolLevel)

        // Legacy toolsVerified check on mLegacyBasic migrates to BASIC only (blocked from OpenCode).
        val legacyCheck = ModelCheck(
            providerId = openRouter.id,
            modelId = mLegacyBasic.id,
            fingerprint = modelCheckFingerprint(cred.provider, mLegacyBasic),
            checkedAt = now,
            durationMs = 100L,
            status = ModelCheckStatus.OK,
            toolsVerified = true,
            credentialId = cred.credentialId,
            toolLevel = null,
        )
        val smallCtxCheck = strongCheck.copy(
            modelId = mSmallCtx.id,
            fingerprint = modelCheckFingerprint(cred.provider, mSmallCtx),
        )

        var settings = Settings(
            providers = listOf(openRouter),
            freeRouter = FreeRouterSettings(
                enabled = true,
                approvedModelIds = openRouter.models.map { it.id },
                selectionMode = ModelSelectionMode.AUTO,
            ),
        ).grantConsent(openRouter, openRouter.models, setOf(ConsentScope.PROBE, ConsentScope.CHAT, ConsentScope.PROGRAMMING))
            .recordModelCheck(strongCheck)
            .recordModelCheck(fastMidCheck)
            .recordModelCheck(fastWeakCheck)
            .recordModelCheck(legacyCheck)
            .recordModelCheck(smallCtxCheck)
            .normalized()

        // Make mFastMid much faster than mStrong -> mStrong still wins primary, mFastMid wins small_model!
        settings = settings.recordRouteObservation(
            FreeRoute(cred.provider, mFastMid, credentialId = cred.credentialId),
            RouteObservation(succeeded = true, durationMs = 200L, meaningfulTtftMs = 200L, mode = TelemetryMode.PROGRAMMING),
            now = now + 1_000L,
        ).recordRouteObservation(
            FreeRoute(cred.provider, mStrong, credentialId = cred.credentialId),
            RouteObservation(succeeded = true, durationMs = 3_500L, meaningfulTtftMs = 3_500L, mode = TelemetryMode.PROGRAMMING),
            now = now + 1_000L,
        )

        // 2. Verify Programming ranking: floor 60, context >= 32k, AGENT-only, main vs small_model.
        val decision = settings.rankProgrammingRoutes(ProgrammingRankingRequest(now = now + 2_000L))
        assertEquals(listOf(mStrong.id, mFastMid.id), decision.routes.map { it.model.id })
        val primary = requireNotNull(decision.primary)
        val small = requireNotNull(decision.smallModel)
        assertEquals(mStrong.id, primary.route.model.id)
        assertEquals(mFastMid.id, small.route.model.id)
        assertNotEquals(primary.route.model.id, small.route.model.id)

        val blocked = decision.blocked.associate { it.model.id to it.reason }
        assertEquals(RouteBlockReason.BELOW_CODE_QUALITY_FLOOR, blocked[mFastWeak.id])
        assertEquals(RouteBlockReason.INSUFFICIENT_TOOL_LEVEL, blocked[mLegacyBasic.id])
        assertEquals(RouteBlockReason.INSUFFICIENT_CONTEXT, blocked[mSmallCtx.id])

        // Chat eligibility for mLegacyBasic and mFastWeak remains completely intact!
        val chatEligibleIds = settings.automaticRoutes("Oi", now = now + 2_000L).map { it.model.id }.toSet()
        assertTrue(mLegacyBasic.id in chatEligibleIds)
        assertTrue(mFastWeak.id in chatEligibleIds)

        // 3. Verify OpenCode session plan, config, fixed primary, and zero secret persistence.
        val router = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = {
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = error("unused")
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) =
                        TextGenerationResult("ok", params.model.modelId, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("patched"))))
                }
            },
            status = MutableStateFlow(null),
            task = "Corrigir bug no projeto",
            selectedModelId = null,
            conversationId = Uuid.random(),
            now = { now + 3_000L },
        )
        val plan = router.initializeSession()
        val cfg = Json.parseToJsonElement(
            OpenCodeConfig.content("http://127.0.0.1:41111/v1", plan.openCodeModels, plan.smallModelId),
        ).jsonObject
        assertEquals("ren/${mStrong.id}", cfg["model"]!!.jsonPrimitive.content)
        assertEquals("ren/${mFastMid.id}", cfg["small_model"]!!.jsonPrimitive.content)
        assertFalse(cfg.toString().contains(orKey))

        router.completeStep(OpenAiBridgeRequest(mStrong.id.toString(), listOf(UIMessage.user("step")), emptyList(), 2_048, false))
        assertEquals(mStrong.id, router.activeRoute!!.model.id)
        assertEquals(SessionSwitchReason.NONE, router.stepTelemetry.single().switchReason)

        val persistedJson = Json.encodeToString(settings.freeRouter)
        assertFalse(persistedJson.contains(orKey))
    }
}
