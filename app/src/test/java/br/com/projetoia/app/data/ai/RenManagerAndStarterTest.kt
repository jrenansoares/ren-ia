package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.ai.tools.local.VAULT_API_KEY_TOOL_NAME
import br.com.projetoia.app.data.ai.tools.local.buildOpenApiKeyVaultTool
import br.com.projetoia.app.data.ai.tools.local.resolveConnectionService
import br.com.projetoia.app.data.datastore.DEFAULT_PROVIDERS
import br.com.projetoia.app.data.datastore.DEFAULT_STARTER_MODEL_ID
import br.com.projetoia.app.data.datastore.DEFAULT_STARTER_PROVIDER_ID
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
    fun openRouterPlainTextProbeOmitsRequireParametersAndUses1024MaxTokens() = runBlocking {
        val token = "probe-or"
        val model = Model(modelId = "deepseek/deepseek-r1:free", chatSupported = true)
        val setting = ProviderSetting.OpenAI(
            baseUrl = "https://openrouter.ai/api/v1",
            apiKey = "fake",
            models = listOf(model),
        )
        var textCallMaxTokens: Int? = null
        var textCallHadCustomBody = true
        var toolCallHadCustomBody = false
        var sum = 0
        val fake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = listOf(model)
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = error("unused")
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                val part = if (params.tools.isEmpty()) {
                    textCallMaxTokens = params.maxTokens
                    textCallHadCustomBody = params.customBody.isNotEmpty()
                    val operands = Regex("Compute (\\d+) \\+ (\\d+)").find(messages.single().toText())!!
                    sum = operands.groupValues[1].toInt() + operands.groupValues[2].toInt()
                    UIMessagePart.Text("$token|$sum")
                } else {
                    toolCallHadCustomBody = params.customBody.any { it.key == "provider" }
                    UIMessagePart.Tool("tc-1", "connection_probe", "{\"token\":\"$token\",\"sum\":$sum}")
                }
                return TextGenerationResult("id", model.modelId, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(part)))
            }
        }
        val check = ModelProbe({ fake }, nonce = { token }).check(setting, model)
        assertEquals(ModelCheckStatus.OK, check.status)
        assertTrue(check.toolsVerified)
        assertEquals(1024, textCallMaxTokens)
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
}
