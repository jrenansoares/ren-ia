package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.ai.tools.local.VAULT_API_KEY_TOOL_NAME
import br.com.projetoia.app.data.ai.tools.local.buildOpenApiKeyVaultTool
import br.com.projetoia.app.data.ai.tools.local.resolveConnectionService
import br.com.projetoia.app.data.datastore.DEFAULT_PROVIDERS
import br.com.projetoia.app.data.datastore.DEFAULT_STARTER_MODEL_ID
import br.com.projetoia.app.data.datastore.DEFAULT_STARTER_PROVIDER_ID
import br.com.projetoia.app.data.datastore.getCurrentChatModel
import br.com.projetoia.app.data.datastore.normalized
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class RenManagerAndStarterTest {
    @Test
    fun keylessPollinationsStarterIsConfirmedFreeAndLowestFallbackPriority() {
        val starterProvider = DEFAULT_PROVIDERS.single { it.id == DEFAULT_STARTER_PROVIDER_ID }
        val starterModel = starterProvider.models.single { it.id == DEFAULT_STARTER_MODEL_ID }
        assertTrue(isPollinationsAnonymousProvider(starterProvider))
        assertTrue(starterProvider.apiKey.isBlank())
        assertTrue(canProbeModel(starterProvider, starterModel))
        assertTrue(isConfirmedFreeProbe(starterProvider, starterModel))
        assertEquals(6, providerFallbackPriority(starterProvider))
        assertTrue(providerFallbackPriority(starterProvider) > providerFallbackPriority(ConnectionService.OPENROUTER.configure("k")))
    }

    @Test
    fun normalizationPromotesUnconfiguredOpenRouterDefaultToKeylessStarterAndPlacesItFirst() {
        val openRouterWithoutKey = DEFAULT_PROVIDERS.single {
            it is ProviderSetting.OpenAI && it.baseUrl == "https://openrouter.ai/api/v1"
        }
        val legacySettings = br.com.projetoia.app.data.datastore.Settings(
            providers = listOf(openRouterWithoutKey),
            chatModelId = br.com.projetoia.app.data.datastore.DEFAULT_AUTO_MODEL_ID,
            fastModelId = br.com.projetoia.app.data.datastore.DEFAULT_AUTO_MODEL_ID,
            translateModeId = br.com.projetoia.app.data.datastore.DEFAULT_AUTO_MODEL_ID,
        )

        val normalized = legacySettings.normalized()

        assertEquals(DEFAULT_STARTER_PROVIDER_ID, normalized.providers.first().id)
        assertEquals(DEFAULT_STARTER_MODEL_ID, normalized.chatModelId)
        assertEquals(DEFAULT_STARTER_MODEL_ID, normalized.fastModelId)
        assertEquals(DEFAULT_STARTER_MODEL_ID, normalized.translateModeId)
        assertEquals(DEFAULT_STARTER_MODEL_ID, normalized.getCurrentChatModel()?.id)
    }

    @Test
    fun normalizationPreservesConfiguredOpenRouterSelection() {
        val configuredOpenRouter = (DEFAULT_PROVIDERS.single {
            it is ProviderSetting.OpenAI && it.baseUrl == "https://openrouter.ai/api/v1"
        } as ProviderSetting.OpenAI).copy(apiKey = "sk-or-test")
        val settings = br.com.projetoia.app.data.datastore.Settings(
            providers = listOf(configuredOpenRouter),
            chatModelId = br.com.projetoia.app.data.datastore.DEFAULT_AUTO_MODEL_ID,
        )

        val normalized = settings.normalized()

        assertEquals(br.com.projetoia.app.data.datastore.DEFAULT_AUTO_MODEL_ID, normalized.chatModelId)
        assertEquals(br.com.projetoia.app.data.datastore.DEFAULT_AUTO_MODEL_ID, normalized.getCurrentChatModel()?.id)
    }

    @Test
    fun openRouterStreamingChatProbeOmitsRequireParametersAndUses16MaxTokens() = runBlocking {
        val token = "probe-or"
        val model = Model(
            modelId = "deepseek/deepseek-r1:free",
            chatSupported = true,
            contextLength = PROGRAMMING_MIN_CONTEXT_TOKENS,
            pricing = me.rerere.ai.provider.ModelPricing(prompt = "0", completion = "0"),
        )
        val setting = ProviderSetting.OpenAI(
            baseUrl = "https://openrouter.ai/api/v1",
            apiKey = "fake",
            models = listOf(model),
        )
        var textCallMaxTokens: Int? = null
        var textCallHadCustomBody = true
        var toolCallHadCustomBody = false
        val fake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = listOf(model)
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = kotlinx.coroutines.flow.flow {
                textCallMaxTokens = params.maxTokens
                textCallHadCustomBody = params.customBody.isNotEmpty()
                emit(StreamChunk.TextDelta("t1", "OK"))
            }
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                toolCallHadCustomBody = params.customBody.any { it.key == "provider" }
                return if (messages.size == 1) {
                    val operands = Regex("equal to (\\d+) \\+ (\\d+)").find(messages.single().toText())!!
                    val sum = operands.groupValues[1].toInt() + operands.groupValues[2].toInt()
                    val part = UIMessagePart.Tool(
                        "tc-1",
                        "connection_probe",
                        """{"token":"$token","sum":$sum,"options":{"mode":"verify","strict":true},"tags":["probe","v2"]}""",
                    )
                    TextGenerationResult("id-1", model.modelId, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(part)))
                } else {
                    val ack = Regex("ACK:([A-Za-z0-9_-]+)").find(messages.last().toText())!!.value
                    TextGenerationResult("id-2", model.modelId, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(ack))))
                }
            }
        }
        val check = ModelProbe({ fake }, nonce = { token }).check(setting, model)
        assertEquals(ModelCheckStatus.OK, check.status)
        assertTrue(check.toolsVerified)
        assertEquals(ToolCapabilityLevel.AGENT, check.toolLevel)
        assertEquals(CHAT_PROBE_MAX_TOKENS, textCallMaxTokens)
        assertFalse(textCallHadCustomBody)
        assertTrue(toolCallHadCustomBody)
    }

    @Test
    fun resolveConnectionServiceHandlesCommonAliases() {
        assertEquals(ConnectionService.NVIDIA, resolveConnectionService("nvidia"))
        assertEquals(ConnectionService.NVIDIA, resolveConnectionService("NIM"))
        assertEquals(ConnectionService.GOOGLE, resolveConnectionService("gemini"))
        assertEquals(ConnectionService.GOOGLE, resolveConnectionService("Google AI Studio"))
        assertEquals(ConnectionService.GROQ, resolveConnectionService("groq"))
        assertEquals(ConnectionService.OPENROUTER, resolveConnectionService("OpenRouter"))
        assertEquals(ConnectionService.DEEPSEEK, resolveConnectionService("deepseek"))
        assertEquals(ConnectionService.HUGGINGFACE, resolveConnectionService("hf"))
        assertNull(resolveConnectionService("   "))
    }

    @Test
    fun vaultToolRequiresHitlApprovalAndRefusesDirectExecution() = runBlocking {
        val tool = buildOpenApiKeyVaultTool()
        assertEquals(VAULT_API_KEY_TOOL_NAME, tool.name)
        assertTrue(tool.needsApproval(JsonObject(emptyMap())))
        try {
            tool.execute(JsonObject(emptyMap()))
            fail("Vault tool must never execute outside UI HITL flow")
        } catch (_: IllegalStateException) {
            // Expected
        }
    }

    @Test
    fun keylessStartersEnterChatPoolWithoutTrustAndStayOutOfProgramming() {
        val settings = br.com.projetoia.app.data.datastore.Settings(providers = DEFAULT_PROVIDERS)
        val eligible = settings.evaluateAutomaticRoutes(
            RouteHardFilterSpec(scope = ConsentScope.CHAT, now = 1_000_000L),
        ).eligible
        val hosts = eligible.mapNotNull { route ->
            runCatching { java.net.URI((route.provider as ProviderSetting.OpenAI).baseUrl).host }.getOrNull()
        }.toSet()
        assertTrue("text.pollinations.ai" in hosts)
        assertTrue("api.kilo.ai" in hosts)
        assertTrue("oai.endpoints.kepler.ai.cloud.ovh.net" in hosts)
        assertTrue("oai.aihorde.net" in hosts)
        // Keyless/opaque never enters Programming.
        assertTrue(settings.programmingRoutes(now = 1_000_000L).none { isKeylessAnonymousProvider(it.provider) })
    }
}
