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
    fun unknownContextStaysUnknownAndPricingIsParsed() = runBlocking {
        val body = """
            {"data":[
              {"id":"vendor/free:free","pricing":{"prompt":"0","completion":"0","request":"0"},
               "top_provider":{"context_length":131072,"max_completion_tokens":8192}},
              {"id":"vendor/paid","pricing":{"prompt":"0.000001","completion":"0.000002"}},
              {"id":"vendor/mystery"}
            ]}
        """.trimIndent()
        val models = OpenAIProvider(clientReturning(body)).listModels(
            ProviderSetting.OpenAI(baseUrl = "https://openrouter.ai/api/v1", apiKey = "fake")
        )
        assertEquals(131072, models[0].contextLength)
        assertEquals(8192, models[0].maxOutputTokens)
        assertEquals("0", models[0].pricing?.prompt)
        assertEquals("0", models[0].pricing?.completion)
        assertNull(models[1].contextLength)
        assertEquals("0.000001", models[1].pricing?.prompt)
        assertNull(models[2].contextLength)
        assertNull(models[2].maxOutputTokens)
        assertNull(models[2].pricing)
    }

    @Test
    fun unknownPricingComponentsArePreserved() = runBlocking {
        val body = """
            {"data":[
              {"id":"vendor/free:free","pricing":{"prompt":"0","completion":"0","web_search":"0.01","surcharge":{"amount":"1"}}}
            ]}
        """.trimIndent()
        val models = OpenAIProvider(clientReturning(body)).listModels(
            ProviderSetting.OpenAI(baseUrl = "https://openrouter.ai/api/v1", apiKey = "fake")
        )
        val pricing = models.single().pricing
        assertEquals("0.01", pricing?.other?.get("web_search"))
        assertTrue(pricing?.other?.containsKey("surcharge") == true)
        assertTrue(pricing?.components()?.contains("0.01") == true)
    }

    @Test
    fun divergentPricingAliasesArePreserved() = runBlocking {
        val body = """
            {"data":[
              {"id":"vendor/a","pricing":{"prompt":"0","input":"0.01","completion":"0","output":"per-token"}},
              {"id":"vendor/b","pricing":{"prompt":"0.0","input":"0","completion":"0","output":"0",
               "reasoning":"0","internal_reasoning":"0.02","input_cache_read":"0","cache_read":"0.03",
               "input_cache_write":"0","cache_write":"unknown"}}
            ]}
        """.trimIndent()
        val models = OpenAIProvider(clientReturning(body)).listModels(
            ProviderSetting.OpenAI(baseUrl = "https://openrouter.ai/api/v1", apiKey = "fake")
        )
        assertEquals("0.01", models[0].pricing?.other?.get("input"))
        assertEquals("per-token", models[0].pricing?.other?.get("output"))
        assertTrue(models[0].pricing?.components()?.contains("0.01") == true)
        // Numerically equal aliases agree and are not duplicated.
        assertFalse(models[1].pricing?.other?.containsKey("input") == true)
        assertFalse(models[1].pricing?.other?.containsKey("output") == true)
        assertEquals("0.02", models[1].pricing?.other?.get("internal_reasoning"))
        assertEquals("0.03", models[1].pricing?.other?.get("cache_read"))
        assertEquals("unknown", models[1].pricing?.other?.get("cache_write"))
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

    @Test
    fun parsesMaxContextLength() = runBlocking {
        val body = """
            {"data": [{"id": "mistral-large-latest", "max_context_length": 262144}]}
        """.trimIndent()
        val provider = OpenAIProvider(clientReturning(body))
        val models = provider.listModels(
            ProviderSetting.OpenAI(baseUrl = "https://api.mistral.ai/v1", apiKey = "fake")
        )
        assertEquals(262144, models.single().contextLength)
        assertEquals(false, models.single().contextLengthIsPrior)
    }
}
