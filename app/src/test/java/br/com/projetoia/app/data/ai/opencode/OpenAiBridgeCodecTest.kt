package br.com.projetoia.app.data.ai.opencode

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAiBridgeCodecTest {
    private fun decode(json: String) = OpenAiBridgeCodec.decode(Json.parseToJsonElement(json).jsonObject)

    @Test
    fun `decodes a tool round trip into the app message model`() {
        val request = decode(
            """
            {"model":"ren-1","stream":true,"max_tokens":20000,
             "messages":[
              {"role":"system","content":"be brief"},
              {"role":"user","content":[{"type":"text","text":"read README"}]},
              {"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function",
                "function":{"name":"read","arguments":"{\"filePath\":\"README.md\"}"}}]},
              {"role":"tool","tool_call_id":"call_1","content":"# Title"}
             ],
             "tools":[{"type":"function","function":{"name":"read","description":"Read a file",
               "parameters":{"type":"object","properties":{"filePath":{"type":"string"}},"required":["filePath"]}}}]}
            """
        )

        assertEquals("ren-1", request.model)
        assertTrue(request.stream)
        assertEquals(8192, request.maxTokens)
        val messages = request.messages
        assertEquals(listOf(MessageRole.SYSTEM, MessageRole.USER, MessageRole.ASSISTANT), messages.map { it.role })
        val call = messages[2].getTools().single()
        assertEquals("call_1", call.toolCallId)
        assertEquals("read", call.toolName)
        assertEquals("{\"filePath\":\"README.md\"}", call.input)
        assertEquals("# Title", (call.output.single() as UIMessagePart.Text).text)
        val tool = request.tools.single()
        assertEquals("read", tool.name)
        assertEquals(listOf("filePath"), (tool.parameters() as InputSchema.Obj).required)
    }

    @Test
    fun `rejects requests the gateway must not serve`() {
        assertThrows(IllegalArgumentException::class.java) {
            decode("""{"model":"m","messages":[{"role":"user","content":"x"},{"role":"tool","tool_call_id":"nope","content":"y"}]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            decode("""{"model":"m","messages":[{"role":"user","content":"x"}],"tools":[{"type":"web_search"}]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            decode("""{"model":"m","messages":[{"role":"user","content":[{"type":"image_url","image_url":{"url":"https://example.com/a.png"}}]}]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            decode("""{"model":"m","messages":[{"role":"system","content":"only system"}]}""")
        }
    }

    private val result = TextGenerationResult(
        id = "r",
        model = "upstream-model",
        message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text("Vou ler."),
                UIMessagePart.Tool(toolCallId = "call_9", toolName = "read", input = "{\"filePath\":\"a.txt\"}"),
            ),
        ),
    )

    @Test
    fun `encodes a non streaming completion`() {
        val json = OpenAiBridgeCodec.completion(result, "ren-1")
        val choice = json["choices"]!!.jsonArray.single().jsonObject
        assertEquals("tool_calls", choice["finish_reason"]!!.jsonPrimitive.content)
        val message = choice["message"]!!.jsonObject
        assertEquals("Vou ler.", message["content"]!!.jsonPrimitive.content)
        val call = message["tool_calls"]!!.jsonArray.single().jsonObject
        assertEquals("call_9", call["id"]!!.jsonPrimitive.content)
        assertEquals("{\"filePath\":\"a.txt\"}", call["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content)
        assertEquals("ren-1", json["model"]!!.jsonPrimitive.content)
    }

    @Test
    fun `streams the same completion as server sent events ending in DONE`() {
        val lines = OpenAiBridgeCodec.sse(result, "ren-1").trimEnd().split("\n\n")
        assertTrue(lines.all { it.startsWith("data: ") })
        assertEquals("data: [DONE]", lines.last())
        val chunks = lines.dropLast(1).map { Json.parseToJsonElement(it.removePrefix("data: ")).jsonObject }
        assertTrue(chunks.all { it["object"]!!.jsonPrimitive.content == "chat.completion.chunk" })
        val deltas = chunks.mapNotNull { it["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("delta")?.jsonObject }
        assertEquals("Vou ler.", deltas.mapNotNull { it["content"]?.jsonPrimitive?.content }.joinToString(""))
        val call = deltas.mapNotNull { it["tool_calls"]?.jsonArray?.single()?.jsonObject }.single()
        assertEquals(0, call["index"]!!.jsonPrimitive.int)
        assertEquals("read", call["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        val finish = chunks.mapNotNull { it["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("finish_reason") }
            .map { it.toString() }.last { it != "null" }
        assertEquals("\"tool_calls\"", finish)
    }
}
