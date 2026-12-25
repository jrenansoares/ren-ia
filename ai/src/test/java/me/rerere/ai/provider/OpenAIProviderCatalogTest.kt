package me.rerere.ai.provider

import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class OpenAIProviderCatalogTest {
    private fun clientReturning(body: String, assertRequest: (okhttp3.Request) -> Unit = {}): OkHttpClient =
        OkHttpClient.Builder().addInterceptor { chain ->
            assertRequest(chain.request())
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody())
                .build()
        }.build()

    @Test
    fun parsesRichMetadataFromDataArray() = runBlocking {
        val body = """
            {
              "data": [
                {
                  "id": "deepseek/deepseek-r1:free",
                  "name": "DeepSeek R1 (free)",
                  "context_length": 65536,
                  "supported_parameters": ["tools", "reasoning"],
                  "architecture": {
                    "input_modalities": ["text", "image"],
                    "output_modalities": ["text"]
                  }
                },
                {
                  "id": "text-embedding-3-small",
                  "type": "embedding"
                }
              ]
            }
        """.trimIndent()
        val provider = OpenAIProvider(clientReturning(body))
        val models = provider.listModels(
            ProviderSetting.OpenAI(baseUrl = "https://openrouter.ai/api/v1", apiKey = "fake")
        )
        assertEquals(2, models.size)
        val r1 = models[0]
        assertEquals("deepseek/deepseek-r1:free", r1.modelId)
        assertEquals("DeepSeek R1 (free)", r1.displayName)
        assertEquals(65536, r1.contextLength)
        assertEquals(true, r1.chatSupported)
        assertTrue(ModelAbility.TOOL in r1.abilities)
        assertTrue(ModelAbility.REASONING in r1.abilities)
        assertTrue(Modality.IMAGE in r1.inputModalities)
        assertEquals(false, models[1].chatSupported)
    }

    @Test
    fun parsesTopLevelArrayWithoutAuthorizationHeaderWhenKeyIsBlank() = runBlocking {
        val body = """
            [
              {
                "name": "openai-fast",
                "tools": true,
                "reasoning": true,
                "vision": false,
                "input_modalities": ["text"],
                "output_modalities": ["text"]
              }
            ]
        """.trimIndent()
        var authHeader: String? = "unset"
        var requestUrl = ""
        val provider = OpenAIProvider(clientReturning(body) { req ->
            authHeader = req.header("Authorization")
            requestUrl = req.url.toString()
        })
        val models = provider.listModels(
            ProviderSetting.OpenAI(baseUrl = "https://text.pollinations.ai/openai/v1", apiKey = "")
        )
        assertNull(authHeader)
        assertEquals("https://text.pollinations.ai/models", requestUrl)
        assertEquals(1, models.size)
        assertEquals("openai-fast", models.single().modelId)
        assertEquals(true, models.single().chatSupported)
        assertTrue(ModelAbility.TOOL in models.single().abilities)
    }

    @Test
    fun parsesModelsFieldFallback() = runBlocking {
        val body = """{"models":[{"id":"qwen2.5-coder","context_window":32768,"supports_function_calling":true}]}"""
        val provider = OpenAIProvider(clientReturning(body))
        val models = provider.listModels(
            ProviderSetting.OpenAI(baseUrl = "https://example.test/v1", apiKey = "fake")
        )
        assertEquals(1, models.size)
        assertEquals("qwen2.5-coder", models.single().modelId)
        assertEquals(32768, models.single().contextLength)
        assertTrue(ModelAbility.TOOL in models.single().abilities)
    }
}
