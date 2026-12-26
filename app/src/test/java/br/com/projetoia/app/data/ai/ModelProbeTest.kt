package br.com.projetoia.app.data.ai

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.*
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class ModelProbeTest {
    @Test fun toolProbeActuallySendsToolsWhenCatalogMetadataIsMissingForProgrammingCandidate() = runBlocking {
        val token = "probe-test"
        val model = Model(modelId = "test-model", chatSupported = true, contextLength = PROGRAMMING_MIN_CONTEXT_TOKENS)
        val setting = ProviderSetting.OpenAI(baseUrl = "https://example.test/v1", apiKey = "fake", models = listOf(model))
        var streamCalls = 0
        var toolCalls = 0
        val fake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = listOf(model)
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                streamCalls++
                assertEquals(CHAT_PROBE_MAX_TOKENS, params.maxTokens)
                assertTrue(params.tools.isEmpty())
                emit(StreamChunk.TextDelta("t1", "OK"))
                emit(StreamChunk.Finish(finishReason = "stop"))
            }
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                toolCalls++
                assertTrue(ModelAbility.TOOL in params.model.abilities)
                assertEquals("connection_probe", params.tools.single().name)
                return if (toolCalls == 1) {
                    val operands = Regex("equal to (\\d+) \\+ (\\d+)").find(messages.single().toText())!!
                    val sum = operands.groupValues[1].toInt() + operands.groupValues[2].toInt()
                    val part = UIMessagePart.Tool(
                        "test-call",
                        "connection_probe",
                        """{"token":"$token","sum":$sum,"options":{"mode":"verify","strict":true},"tags":["probe","v2"]}""",
                    )
                    TextGenerationResult("test-1", model.modelId, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(part)))
                } else {
                    val ack = Regex("ACK:([A-Za-z0-9_-]+)").find(messages.last().toText())!!.value
                    TextGenerationResult("test-2", model.modelId, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(ack))))
                }
            }
        }
        val result = ModelProbe({ fake }, nonce = { token }).check(setting, model)
        assertEquals(1, streamCalls)
        assertEquals(2, toolCalls)
        assertEquals(ModelCheckStatus.OK, result.status)
        assertTrue(result.toolsVerified)
        assertEquals(ModelCheckStatus.OK, result.toolStatus)
        assertEquals(ModelCheckStatus.OK, result.agentToolStatus)
        assertEquals(ToolCapabilityLevel.AGENT, result.toolLevel)
        assertFalse(ModelAbility.TOOL in model.abilities)
    }
}
