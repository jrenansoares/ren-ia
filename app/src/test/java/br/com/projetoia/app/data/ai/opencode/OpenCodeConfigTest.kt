package br.com.projetoia.app.data.ai.opencode

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeConfigTest {
    private val models = listOf(
        OpenCodeModel(id = "m-known", name = "Known", contextLength = 131072, maxOutputTokens = 8192),
        OpenCodeModel(id = "m-small", name = "Small", contextLength = 32768, maxOutputTokens = 4096),
    )

    private fun config() = Json.parseToJsonElement(OpenCodeConfig.content("http://127.0.0.1:41234/v1", models)).jsonObject

    @Test
    fun `only the app gateway provider is enabled and its key comes from the environment`() {
        val config = config()
        assertEquals(listOf("ren"), config["enabled_providers"]!!.jsonArray.map { it.jsonPrimitive.content })
        val ren = config["provider"]!!.jsonObject["ren"]!!.jsonObject
        assertEquals("@ai-sdk/openai-compatible", ren["npm"]!!.jsonPrimitive.content)
        val options = ren["options"]!!.jsonObject
        assertEquals("http://127.0.0.1:41234/v1", options["baseURL"]!!.jsonPrimitive.content)
        assertEquals("{env:${OpenCodeConfig.TOKEN_ENV}}", options["apiKey"]!!.jsonPrimitive.content)
        assertEquals("ren/m-known", config["model"]!!.jsonPrimitive.content)
        // The gateway replies only when the model is done: no short header or chunk timeout.
        listOf("timeout", "headerTimeout", "chunkTimeout").forEach {
            assertEquals(OpenCodeConfig.REQUEST_TIMEOUT_MS, options[it]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun `models keep tool calling and announce only their real known context`() {
        val models = config()["provider"]!!.jsonObject["ren"]!!.jsonObject["models"]!!.jsonObject
        assertEquals(setOf("m-known", "m-small"), models.keys)
        assertTrue(models["m-known"]!!.jsonObject["tool_call"]!!.jsonPrimitive.boolean)
        assertEquals(131072, models["m-known"]!!.jsonObject["limit"]!!.jsonObject["context"]!!.jsonPrimitive.int)
        assertEquals(32768, models["m-small"]!!.jsonObject["limit"]!!.jsonObject["context"]!!.jsonPrimitive.int)
        assertEquals(4096, models["m-small"]!!.jsonObject["limit"]!!.jsonObject["output"]!!.jsonPrimitive.int)
    }

    @Test
    fun `edits and shell always ask and nothing leaves the project`() {
        val permission = config()["permission"]!!.jsonObject
        assertEquals("ask", permission["edit"]!!.jsonPrimitive.content)
        assertEquals("ask", permission["bash"]!!.jsonPrimitive.content)
        assertEquals("allow", permission["read"]!!.jsonPrimitive.content)
        listOf("external_directory", "webfetch", "websearch", "task", "skill", "question").forEach {
            assertEquals(it, "deny", permission[it]!!.jsonPrimitive.content)
        }
        assertEquals(permission, Json.parseToJsonElement(OpenCodeConfig.permission()).jsonObject)
    }

    @Test
    fun `network side features are off`() {
        val config = config()
        assertFalse(config["autoupdate"]!!.jsonPrimitive.boolean)
        assertEquals("disabled", config["share"]!!.jsonPrimitive.content)
        assertFalse(config["lsp"]!!.jsonPrimitive.boolean)
        assertFalse(config["formatter"]!!.jsonPrimitive.boolean)
        assertEquals(0, config["mcp"]!!.jsonObject.size)
    }

    @Test
    fun `refuses to build a configuration without approved models`() {
        assertThrows(IllegalArgumentException::class.java) { OpenCodeConfig.content("http://127.0.0.1:1/v1", emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { OpenCodeConfig.content("http://10.0.0.2:1/v1", models) }
        // Unknown context is refused instead of being announced as an invented number.
        assertThrows(IllegalArgumentException::class.java) {
            OpenCodeConfig.content("http://127.0.0.1:1/v1", listOf(OpenCodeModel("m-x", "X", null, maxOutputTokens = 8192)))
        }
        // Unknown output limit is refused too: never announced as invented 8192.
        assertThrows(IllegalArgumentException::class.java) {
            OpenCodeConfig.content("http://127.0.0.1:1/v1", listOf(OpenCodeModel("m-x", "X", 131072, maxOutputTokens = null)))
        }
    }
}
