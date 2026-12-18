package br.com.projetoia.app.data.ai.opencode

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeAcpTest {
    private fun frame(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun `requests follow json rpc 2 and declare no client file or terminal access`() {
        val init = frame(OpenCodeAcp.initialize(1))
        assertEquals("2.0", init["jsonrpc"]!!.jsonPrimitive.content)
        assertEquals("initialize", init["method"]!!.jsonPrimitive.content)
        val params = init["params"]!!.jsonObject
        assertEquals(1, params["protocolVersion"]!!.jsonPrimitive.int)
        val caps = params["clientCapabilities"]!!.jsonObject
        assertEquals("false", caps["terminal"]!!.jsonPrimitive.content)
        assertEquals("false", caps["fs"]!!.jsonObject["writeTextFile"]!!.jsonPrimitive.content)

        val session = frame(OpenCodeAcp.newSession(2, "/workspace/demo"))
        assertEquals("/workspace/demo", session["params"]!!.jsonObject["cwd"]!!.jsonPrimitive.content)
        assertEquals(0, session["params"]!!.jsonObject["mcpServers"]!!.jsonArray.size)

        val prompt = frame(OpenCodeAcp.prompt(3, "ses_1", "olá"))
        val block = prompt["params"]!!.jsonObject["prompt"]!!.jsonArray.single().jsonObject
        assertEquals("text", block["type"]!!.jsonPrimitive.content)
        assertEquals("olá", block["text"]!!.jsonPrimitive.content)

        val answer = frame(OpenCodeAcp.permissionResponse(JsonPrimitive(7), "once"))
        val outcome = answer["result"]!!.jsonObject["outcome"]!!.jsonObject
        assertEquals("selected", outcome["outcome"]!!.jsonPrimitive.content)
        assertEquals("once", outcome["optionId"]!!.jsonPrimitive.content)
        val cancelled = frame(OpenCodeAcp.permissionResponse(JsonPrimitive(8), null))
        assertEquals("cancelled", cancelled["result"]!!.jsonObject["outcome"]!!.jsonObject["outcome"]!!.jsonPrimitive.content)
    }

    @Test
    fun `agent text and tools become chat parts`() {
        val turn = OpenCodeTurn(sessionId = "ses_1", promptRequestId = 3)
        turn.apply(frame("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"ses_1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Lendo"}}}}"""))
        turn.apply(frame("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"ses_1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":" o README"}}}}"""))
        turn.apply(frame("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"ses_1","update":{"sessionUpdate":"tool_call","toolCallId":"call_1","title":"read","kind":"read","status":"pending","rawInput":{"filePath":"README.md"}}}}"""))
        turn.apply(frame("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"ses_1","update":{"sessionUpdate":"tool_call_update","toolCallId":"call_1","status":"completed","rawOutput":{"output":"# Title"}}}}"""))
        turn.apply(frame("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"ses_1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Pronto."}}}}"""))

        val parts = turn.message.parts
        assertEquals("Lendo o README", (parts[0] as UIMessagePart.Text).text)
        val tool = parts[1] as UIMessagePart.Tool
        assertEquals("call_1", tool.toolCallId)
        assertEquals("read", tool.toolName)
        assertEquals("{\"filePath\":\"README.md\"}", tool.input)
        assertEquals("# Title", (tool.output.single() as UIMessagePart.Text).text)
        assertEquals("Pronto.", (parts[2] as UIMessagePart.Text).text)
    }

    @Test
    fun `permission request becomes a pending tool with the allow once and reject options`() {
        val turn = OpenCodeTurn(sessionId = "ses_1", promptRequestId = 3)
        val signal = turn.apply(frame("""{"jsonrpc":"2.0","id":0,"method":"session/request_permission","params":{"sessionId":"ses_1","toolCall":{"toolCallId":"call_2","title":"write","kind":"edit","rawInput":{"filePath":"nota.txt","content":"oi"}},"options":[{"optionId":"once","kind":"allow_once","name":"Allow once"},{"optionId":"always","kind":"allow_always","name":"Always allow"},{"optionId":"reject","kind":"reject_once","name":"Reject"}]}}"""))

        assertEquals(
            OpenCodeSignal.Permission(rpcId = JsonPrimitive(0), toolCallId = "call_2", allowOptionId = "once", rejectOptionId = "reject"),
            signal,
        )
        val tool = turn.message.getTools().single()
        assertEquals(ToolApprovalState.Pending, tool.approvalState)
        assertTrue(tool.input.contains("nota.txt"))
    }

    @Test
    fun `always allow is never chosen automatically when it is the only allow option`() {
        val turn = OpenCodeTurn(sessionId = "ses_1", promptRequestId = 3)
        val signal = turn.apply(frame("""{"jsonrpc":"2.0","id":5,"method":"session/request_permission","params":{"sessionId":"ses_1","toolCall":{"toolCallId":"c"},"options":[{"optionId":"always","kind":"allow_always","name":"Always"},{"optionId":"reject","kind":"reject_once","name":"Reject"}]}}"""))
        assertEquals(null, (signal as OpenCodeSignal.Permission).allowOptionId)
    }

    @Test
    fun `other sessions are ignored and the prompt response ends the turn`() {
        val turn = OpenCodeTurn(sessionId = "ses_1", promptRequestId = 3)
        assertNull(turn.apply(frame("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"other","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"x"}}}}""")))
        assertTrue(turn.message.parts.isEmpty())
        assertNull(turn.apply(frame("""{"jsonrpc":"2.0","id":99,"result":{"stopReason":"end_turn"}}""")))
        assertEquals(OpenCodeSignal.Finished("end_turn"), turn.apply(frame("""{"jsonrpc":"2.0","id":3,"result":{"stopReason":"end_turn"}}""")))
        assertEquals(
            OpenCodeSignal.Failed("Nenhuma IA gratuita respondeu"),
            turn.apply(frame("""{"jsonrpc":"2.0","id":3,"error":{"code":-32603,"message":"Nenhuma IA gratuita respondeu"}}""")),
        )
    }

    @Test
    fun `unknown agent requests are answered as unsupported instead of hanging`() {
        val turn = OpenCodeTurn(sessionId = "ses_1", promptRequestId = 3)
        val signal = turn.apply(frame("""{"jsonrpc":"2.0","id":11,"method":"fs/read_text_file","params":{"sessionId":"ses_1","path":"/etc/passwd"}}"""))
        assertEquals(OpenCodeSignal.Unsupported(JsonPrimitive(11)), signal)
        val error = frame(OpenCodeAcp.methodNotFound(JsonPrimitive(11)))
        assertEquals(-32601, error["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
    }
}
