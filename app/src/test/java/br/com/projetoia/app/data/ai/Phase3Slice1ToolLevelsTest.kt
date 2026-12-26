package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.normalized
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelPricing
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderResponseMetadata
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase3Slice1ToolLevelsTest {
    private val model = Model(
        modelId = "qwen/qwen3-coder:free",
        displayName = "Qwen3 Coder",
        chatSupported = true,
        contextLength = 131_072,
        pricing = ModelPricing(prompt = "0", completion = "0"),
    )
    private val openRouter = ProviderSetting.OpenAI(
        name = "OpenRouter",
        baseUrl = "https://openrouter.ai/api/v1",
        apiKey = "fake-or-key",
        models = listOf(model),
    )

    @Test
    fun legacyToolsVerifiedMigratesToAtMostBasicAndNeverEntersAutomaticOpenCode() {
        val now = 100_000_000L
        val cred = openRouter.resolvedCredentials().single()
        val legacyCheck = ModelCheck(
            providerId = openRouter.id,
            modelId = model.id,
            fingerprint = modelCheckFingerprint(cred.provider, model),
            checkedAt = now,
            durationMs = 120L,
            status = ModelCheckStatus.OK,
            toolsVerified = true,
            credentialId = cred.credentialId,
            toolLevel = null, // Legacy JSON without toolLevel
        )
        // Simulate JSON deserialization from older version.
        val legacyJson = Json.encodeToString(
            FreeRouterSettings(
                enabled = true,
                approvedModelIds = listOf(model.id),
                modelChecks = listOf(legacyCheck),
            ),
        )
        val decoded = Settings(
            providers = listOf(openRouter),
            freeRouter = Json.decodeFromString(legacyJson),
        ).grantConsent(openRouter, listOf(model), setOf(ConsentScope.PROBE, ConsentScope.CHAT, ConsentScope.PROGRAMMING))
            .normalized()

        val normProv = decoded.providers.first { it.id == openRouter.id }
        val normModel = normProv.models.first { it.id == model.id }
        val normalizedCheck = decoded.modelCheck(normProv, normModel)!!
        assertEquals(ToolCapabilityLevel.BASIC, normalizedCheck.toolLevel)
        assertEquals(ToolCapabilityLevel.BASIC, decoded.effectiveToolLevel(normProv, normModel, now = now + 1_000L))
        assertFalse(decoded.hasAgentToolVerification(normProv, normModel, now = now + 1_000L))

        // Chat still works, but automatic Programming/OpenCode rejects BASIC-only!
        assertEquals(listOf(normModel.id), decoded.automaticRoutes("Oi", now = now + 1_000L).map { it.model.id })
        assertTrue(decoded.programmingRoutes(now = now + 1_000L).isEmpty())
    }

    @Test
    fun basicProbeValidatesModeratelyComplexSchemaAndRejectsIncompleteArguments() = runBlocking {
        val token = "tok-schema-42"
        val badArgsFake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = listOf(model)
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                emit(StreamChunk.TextDelta("t", "OK"))
            }
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                // Missing nested options & tags -> flat legacy shape must fail BASIC!
                val operands = Regex("equal to (\\d+) \\+ (\\d+)").find(messages.single().toText())!!
                val sum = operands.groupValues[1].toInt() + operands.groupValues[2].toInt()
                val part = UIMessagePart.Tool("c1", "connection_probe", """{"token":"$token","sum":$sum}""")
                return TextGenerationResult("r1", model.modelId, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(part)))
            }
        }

        val failedBasic = ModelProbe({ badArgsFake }, now = { 5_000L }, nonce = { token }).check(openRouter, model)
        // Chat status stays OK (chat eligibility preserved!), but toolLevel is NONE.
        assertEquals(ModelCheckStatus.OK, failedBasic.status)
        assertEquals(ModelCheckStatus.INVALID_REPLY, failedBasic.toolStatus)
        assertEquals(ToolCapabilityLevel.NONE, failedBasic.toolLevel)
        assertFalse(failedBasic.toolsVerified)
    }

    @Test
    fun agentProbeRequiresToolResultContinuationAndFailurePreservesChatEligibility() = runBlocking {
        val token = "tok-agent-99"
        var sawToolResultInMessages = false

        // Model that passes BASIC schema + AGENT continuation after tool_result.
        val goodAgentFake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = listOf(model)
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                emit(StreamChunk.ResponseMetadata(ProviderResponseMetadata(httpStatus = 200, actualModel = "qwen/qwen3-coder-2026")))
                emit(StreamChunk.TextDelta("t", "OK"))
            }
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                return if (messages.size == 1) {
                    val operands = Regex("equal to (\\d+) \\+ (\\d+)").find(messages.single().toText())!!
                    val sum = operands.groupValues[1].toInt() + operands.groupValues[2].toInt()
                    val part = UIMessagePart.Tool(
                        "call-agent-1",
                        "connection_probe",
                        """{"token":"$token","sum":$sum,"options":{"mode":"verify","strict":true},"tags":["probe","v2"]}""",
                    )
                    TextGenerationResult("g1", model.modelId, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(part)))
                } else {
                    val toolPart = messages.flatMap { it.getTools() }.single()
                    val toolOutputText = toolPart.output.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
                    sawToolResultInMessages = toolOutputText.contains("receipt") && toolOutputText.contains("rcpt-")
                    val receipt = Regex("\"receipt\":\"([^\"]+)\"").find(toolOutputText)!!.groupValues[1]
                    TextGenerationResult("g2", model.modelId, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("ACK:$receipt"))))
                }
            }
        }

        val now = 200_000_000L
        val agentPass = ModelProbe({ goodAgentFake }, now = { now }, nonce = { token }).check(openRouter, model)
        assertTrue("Continuation turn must include tool_result output", sawToolResultInMessages)
        assertEquals(ModelCheckStatus.OK, agentPass.status)
        assertEquals(ModelCheckStatus.OK, agentPass.toolStatus)
        assertEquals(ModelCheckStatus.OK, agentPass.agentToolStatus)
        assertEquals(ToolCapabilityLevel.AGENT, agentPass.toolLevel)
        assertEquals(now, agentPass.toolVerifiedAt)

        val readySettings = Settings(
            providers = listOf(openRouter),
            freeRouter = FreeRouterSettings(enabled = true, approvedModelIds = listOf(model.id)),
        ).grantConsent(openRouter, listOf(model), setOf(ConsentScope.PROBE, ConsentScope.CHAT, ConsentScope.PROGRAMMING))
            .recordModelCheck(agentPass)
        assertEquals(listOf(model.id), readySettings.programmingRoutes(now = now + 1_000L).map { it.model.id })

        // Model that passes BASIC but fails AGENT (loops on tool call instead of continuing with ACK).
        val loopingAgentFake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = listOf(model)
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                emit(StreamChunk.TextDelta("t", "OK"))
            }
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                val operands = Regex("equal to (\\d+) \\+ (\\d+)").find(messages.first().toText())!!
                val sum = operands.groupValues[1].toInt() + operands.groupValues[2].toInt()
                val part = UIMessagePart.Tool(
                    "call-loop",
                    "connection_probe",
                    """{"token":"$token","sum":$sum,"options":{"mode":"verify","strict":true},"tags":["probe","v2"]}""",
                )
                return TextGenerationResult("g-loop", model.modelId, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(part)))
            }
        }
        val agentFail = ModelProbe({ loopingAgentFake }, now = { now }, nonce = { token }).check(openRouter, model)
        assertEquals(ModelCheckStatus.OK, agentFail.status) // Chat eligibility preserved!
        assertEquals(ModelCheckStatus.OK, agentFail.toolStatus)
        assertEquals(ModelCheckStatus.INVALID_REPLY, agentFail.agentToolStatus)
        assertEquals(ToolCapabilityLevel.BASIC, agentFail.toolLevel)

        val basicOnlySettings = Settings(
            providers = listOf(openRouter),
            freeRouter = FreeRouterSettings(enabled = true, approvedModelIds = listOf(model.id)),
        ).grantConsent(openRouter, listOf(model), setOf(ConsentScope.PROBE, ConsentScope.CHAT, ConsentScope.PROGRAMMING))
            .recordModelCheck(agentFail)
        // Still eligible for CHAT, blocked from automatic Programming/OpenCode!
        assertEquals(listOf(model.id), basicOnlySettings.automaticRoutes("Oi", now = now + 1_000L).map { it.model.id })
        assertTrue(basicOnlySettings.programmingRoutes(now = now + 1_000L).isEmpty())
    }

    @Test
    fun toolValidationExpiresAfter30DaysAndInvalidatesOnRelevantChange() {
        val t0 = 500_000_000L
        val cred = openRouter.resolvedCredentials().single()
        val check = ModelCheck(
            providerId = openRouter.id,
            modelId = model.id,
            fingerprint = modelCheckFingerprint(cred.provider, model),
            checkedAt = t0,
            durationMs = 150L,
            status = ModelCheckStatus.OK,
            toolsVerified = true,
            credentialId = cred.credentialId,
            actualModel = "qwen/qwen3-coder-v1",
            toolLevel = ToolCapabilityLevel.AGENT,
            toolVerifiedAt = t0,
            agentToolStatus = ModelCheckStatus.OK,
        )
        val settings = Settings(
            providers = listOf(openRouter),
            freeRouter = FreeRouterSettings(enabled = true, approvedModelIds = listOf(model.id)),
        ).grantConsent(openRouter, listOf(model), setOf(ConsentScope.PROBE, ConsentScope.CHAT, ConsentScope.PROGRAMMING))
            .recordModelCheck(check)

        // Day 29: still valid AGENT.
        val day29 = t0 + TOOL_VERIFICATION_TTL_MS - 1_000L
        assertEquals(ToolCapabilityLevel.AGENT, settings.effectiveToolLevel(openRouter, model, now = day29))
        assertEquals(listOf(model.id), settings.programmingRoutes(now = day29).map { it.model.id })

        // Day 30 + 1ms: expired -> drops to NONE and removed from Programming!
        val expired = t0 + TOOL_VERIFICATION_TTL_MS + 1L
        assertEquals(ToolCapabilityLevel.NONE, settings.effectiveToolLevel(openRouter, model, now = expired))
        assertTrue(settings.programmingRoutes(now = expired).isEmpty())

        // Relevant change #1: key rotation invalidates fingerprint -> NONE.
        val rotated = openRouter.copy(apiKey = "rotated-key")
        val afterRotate = settings.copy(providers = listOf(rotated))
        assertEquals(ToolCapabilityLevel.NONE, afterRotate.effectiveToolLevel(rotated, model, now = day29))

        // Relevant change #2: actualModel drift reported by provider headers -> NONE.
        val afterModelDrift = settings.recordRouteObservation(
            FreeRoute(cred.provider, model, credentialId = cred.credentialId),
            RouteObservation(
                succeeded = true,
                durationMs = 200L,
                actualModel = "qwen/different-backend-model",
                mode = TelemetryMode.PROGRAMMING,
            ),
            now = t0 + 5_000L,
        )
        assertEquals(ToolCapabilityLevel.NONE, afterModelDrift.effectiveToolLevel(openRouter, model, now = t0 + 6_000L))
        assertTrue(afterModelDrift.programmingRoutes(now = t0 + 6_000L).isEmpty())
    }
}
