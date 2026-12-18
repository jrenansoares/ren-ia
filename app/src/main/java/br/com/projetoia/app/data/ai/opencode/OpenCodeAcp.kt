package br.com.projetoia.app.data.ai.opencode

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/**
 * Agent Client Protocol messages sent to `opencode acp` (JSON-RPC 2.0, one object per line on stdin/stdout).
 * The client declares no file system and no terminal capability: OpenCode uses its own tools inside the project,
 * gated by its permission requests.
 */
internal object OpenCodeAcp {
    private fun request(id: Long, method: String, params: JsonObject) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", method)
        put("params", params)
    }.toString()

    fun initialize(id: Long): String = request(id, "initialize", buildJsonObject {
        put("protocolVersion", 1)
        put("clientCapabilities", buildJsonObject {
            put("fs", buildJsonObject {
                put("readTextFile", false)
                put("writeTextFile", false)
            })
            put("terminal", false)
        })
        put("clientInfo", buildJsonObject {
            put("name", "ren")
            put("version", "alpha16")
        })
    })

    fun newSession(id: Long, cwd: String): String = request(id, "session/new", buildJsonObject {
        put("cwd", cwd)
        put("mcpServers", buildJsonArray {})
    })

    fun prompt(id: Long, sessionId: String, text: String): String = request(id, "session/prompt", buildJsonObject {
        put("sessionId", sessionId)
        put("prompt", buildJsonArray {
            add(buildJsonObject {
                put("type", "text")
                put("text", text)
            })
        })
    })

    fun cancel(sessionId: String): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", "session/cancel")
        put("params", buildJsonObject { put("sessionId", sessionId) })
    }.toString()

    /** [optionId] null means the request is answered as cancelled (denied). */
    fun permissionResponse(rpcId: JsonElement, optionId: String?): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", rpcId)
        put("result", buildJsonObject {
            put("outcome", buildJsonObject {
                if (optionId != null) {
                    put("outcome", "selected")
                    put("optionId", optionId)
                } else {
                    put("outcome", "cancelled")
                }
            })
        })
    }.toString()

    fun methodNotFound(rpcId: JsonElement): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", rpcId)
        put("error", buildJsonObject {
            put("code", -32601)
            put("message", "Not supported by this client")
        })
    }.toString()
}

/** What the runner must do after a message from `opencode acp`. */
internal sealed interface OpenCodeSignal {
    /** [allowOptionId] is only ever a one-time allowance; "always allow" is never offered automatically. */
    data class Permission(
        val rpcId: JsonElement,
        val toolCallId: String,
        val allowOptionId: String?,
        val rejectOptionId: String?,
    ) : OpenCodeSignal

    data class Finished(val stopReason: String) : OpenCodeSignal
    data class Failed(val message: String) : OpenCodeSignal
    data class Unsupported(val rpcId: JsonElement) : OpenCodeSignal
}

/**
 * Folds the ACP messages of one prompt into the single assistant message shown in the chat. Only updates of
 * [sessionId] count; the response to [promptRequestId] ends the turn.
 */
internal class OpenCodeTurn(private val sessionId: String, private val promptRequestId: Long) {
    private val parts = LinkedHashMap<String, UIMessagePart>()
    private var textKey: String? = null
    private var textCount = 0
    private val base = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())

    val message: UIMessage get() = base.copy(parts = parts.values.toList())

    private fun JsonObject.str(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject

    fun apply(frame: JsonObject): OpenCodeSignal? {
        val method = frame.str("method")
        val id = frame["id"]?.takeUnless { it is JsonNull }
        if (method == null) {
            // A response. Only the prompt's own response matters here.
            if ((id as? JsonPrimitive)?.contentOrNull?.toLongOrNull() != promptRequestId) return null
            frame.obj("error")?.let { error ->
                return OpenCodeSignal.Failed((error.str("message") ?: "OpenCode interrompeu a tarefa.").take(500))
            }
            return OpenCodeSignal.Finished(frame.obj("result")?.str("stopReason") ?: "end_turn")
        }
        val params = frame.obj("params")
        return when (method) {
            "session/update" -> {
                if (params?.str("sessionId") == sessionId) params.obj("update")?.let(::update)
                null
            }
            "session/request_permission" -> {
                if (id == null) return null
                if (params?.str("sessionId") != sessionId) return OpenCodeSignal.Unsupported(id)
                permission(id, params)
            }
            else -> if (id != null) OpenCodeSignal.Unsupported(id) else null
        }
    }

    private fun update(update: JsonObject) {
        when (update.str("sessionUpdate")) {
            "agent_message_chunk" -> {
                val text = update.obj("content")?.takeIf { it.str("type") == "text" }?.str("text") ?: return
                val key = textKey ?: "text:${textCount++}".also { textKey = it }
                val current = parts[key] as? UIMessagePart.Text
                parts[key] = UIMessagePart.Text((current?.text ?: "") + text)
            }
            "tool_call" -> {
                textKey = null
                val callId = update.str("toolCallId") ?: return
                val key = "call:$callId"
                val previous = parts[key] as? UIMessagePart.Tool
                parts[key] = UIMessagePart.Tool(
                    toolCallId = callId,
                    toolName = update.str("kind") ?: update.str("title") ?: previous?.toolName ?: "tool",
                    input = input(update) ?: previous?.input ?: "{}",
                    output = previous?.output ?: emptyList(),
                    approvalState = previous?.approvalState ?: ToolApprovalState.Auto,
                )
            }
            "tool_call_update" -> {
                val callId = update.str("toolCallId") ?: return
                val key = "call:$callId"
                val previous = parts[key] as? UIMessagePart.Tool ?: UIMessagePart.Tool(
                    toolCallId = callId,
                    toolName = update.str("kind") ?: update.str("title") ?: "tool",
                    input = "{}",
                )
                val output = when (update.str("status")) {
                    "completed" -> listOf(UIMessagePart.Text(output(update).ifEmpty { "(sem saída)" }))
                    "failed" -> listOf(UIMessagePart.Text("Erro: ${output(update)}".trimEnd()))
                    else -> previous.output
                }
                parts[key] = previous.copy(input = input(update) ?: previous.input, output = output)
            }
            else -> Unit // thoughts, plans, mode and usage updates are not shown in the chat
        }
    }

    private fun input(update: JsonObject): String? = (update["rawInput"] as? JsonObject)?.toString()

    private fun output(update: JsonObject): String {
        when (val raw = update["rawOutput"]) {
            is JsonObject -> (raw.str("output") ?: raw.str("error"))?.let { return it }
            is JsonPrimitive -> raw.contentOrNull?.let { return it }
            else -> Unit
        }
        val content = update["content"] as? JsonArray ?: return ""
        return content.mapNotNull { item ->
            val block = item as? JsonObject ?: return@mapNotNull null
            block.obj("content")?.str("text") ?: block.str("text")
        }.joinToString("\n")
    }

    private fun permission(rpcId: JsonElement, params: JsonObject): OpenCodeSignal.Permission {
        val call = params.obj("toolCall")
        val callId = call?.str("toolCallId") ?: "opencode_permission_$rpcId"
        val options = (params["options"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        fun option(kind: String) = options.firstOrNull { it.str("kind") == kind }?.str("optionId")
        val key = "call:$callId"
        val existing = parts[key] as? UIMessagePart.Tool
        textKey = null
        parts[key] = (existing ?: UIMessagePart.Tool(
            toolCallId = callId,
            toolName = call?.str("kind") ?: call?.str("title") ?: "permission",
            input = (call?.obj("rawInput") ?: buildJsonObject { put("title", call?.str("title") ?: "") }).toString(),
        )).copy(approvalState = ToolApprovalState.Pending)
        return OpenCodeSignal.Permission(
            rpcId = rpcId,
            toolCallId = callId,
            allowOptionId = option("allow_once"),
            rejectOptionId = option("reject_once"),
        )
    }

    /** Applies the decision taken in the chat to the visible tool part. */
    fun decided(toolCallId: String, state: ToolApprovalState) {
        val key = "call:$toolCallId"
        (parts[key] as? UIMessagePart.Tool)?.let { parts[key] = it.copy(approvalState = state) }
    }
}
