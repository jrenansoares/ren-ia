package br.com.projetoia.app.data.ai.opencode

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.util.UUID

/** One OpenAI-compatible chat request received from OpenCode, mapped to the app's own message model. */
internal data class OpenAiBridgeRequest(
    val model: String,
    val messages: List<UIMessage>,
    val tools: List<Tool>,
    val maxTokens: Int?,
    val stream: Boolean,
)

/**
 * OpenAI Chat Completions wire format only. Inference goes through the app's provider adapters (routing, cost
 * policy, keys in the Keystore); tool execution belongs exclusively to OpenCode.
 */
internal object OpenAiBridgeCodec {
    private const val MAX_OUTPUT_TOKENS = 8192
    private val TOOL_NAME = Regex("[a-zA-Z0-9_-]{1,64}")
    private val INLINE_IMAGE = Regex("data:image/(png|jpeg|webp|gif);base64,[A-Za-z0-9+/=]+")

    private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject
    private fun JsonObject.array(key: String): JsonArray = get(key) as? JsonArray ?: JsonArray(emptyList())

    fun decode(body: JsonObject): OpenAiBridgeRequest {
        val model = requireNotNull(body.string("model")) { "Missing model" }
        val messages = mutableListOf<UIMessage>()
        for (element in body.array("messages")) {
            val message = element.jsonObject
            when (message.string("role")) {
                "system", "developer" -> {
                    val text = text(message["content"])
                    if (text.isNotBlank()) messages += UIMessage.system(text)
                }
                "user" -> messages += UIMessage(role = MessageRole.USER, parts = userParts(message["content"]))
                "assistant" -> {
                    val parts = mutableListOf<UIMessagePart>()
                    val content = text(message["content"])
                    if (content.isNotEmpty()) parts += UIMessagePart.Text(content)
                    message.array("tool_calls").forEach { item ->
                        val call = item.jsonObject
                        require(call.string("type") in listOf(null, "function")) { "Unsupported tool call" }
                        val function = requireNotNull(call.obj("function")) { "Missing function" }
                        val name = requireNotNull(function.string("name"))
                        require(TOOL_NAME.matches(name)) { "Invalid tool name" }
                        parts += UIMessagePart.Tool(
                            toolCallId = requireNotNull(call.string("id")) { "Missing tool call id" },
                            toolName = name,
                            input = function.string("arguments")?.ifBlank { "{}" } ?: "{}",
                        )
                    }
                    if (parts.isNotEmpty()) messages += UIMessage(role = MessageRole.ASSISTANT, parts = parts)
                }
                "tool" -> {
                    val id = requireNotNull(message.string("tool_call_id")) { "Missing tool_call_id" }
                    val owner = messages.indexOfLast { m -> m.getTools().any { it.toolCallId == id } }
                    require(owner >= 0) { "Orphan tool result" }
                    val output = text(message["content"]).ifEmpty { "(no output)" }
                    messages[owner] = messages[owner].copy(parts = messages[owner].parts.map {
                        if (it is UIMessagePart.Tool && it.toolCallId == id) it.copy(output = listOf(UIMessagePart.Text(output))) else it
                    })
                }
                else -> throw IllegalArgumentException("Unsupported message role")
            }
        }
        require(messages.any { it.role != MessageRole.SYSTEM }) { "Empty conversation" }
        val tools = body.array("tools").map { element ->
            val tool = element.jsonObject
            require(tool.string("type") == "function") { "Only function tools are supported" }
            val function = requireNotNull(tool.obj("function")) { "Missing function" }
            val name = requireNotNull(function.string("name"))
            require(TOOL_NAME.matches(name)) { "Invalid tool name" }
            val schema = function.obj("parameters") ?: buildJsonObject { put("type", "object") }
            require(schema.string("type") == "object") { "Unsupported tool schema" }
            Tool(
                name = name,
                description = function.string("description").orEmpty(),
                parameters = {
                    InputSchema.Obj(
                        schema.obj("properties") ?: buildJsonObject {},
                        (schema["required"] as? JsonArray)?.map { it.jsonPrimitive.content },
                    )
                },
                execute = { error("Gateway must never execute an OpenCode tool") },
            )
        }
        val max = (body["max_completion_tokens"] ?: body["max_tokens"])?.jsonPrimitive?.intOrNull
        require(max == null || max > 0) { "Invalid max_tokens" }
        return OpenAiBridgeRequest(
            model = model,
            messages = messages,
            tools = tools,
            maxTokens = max?.coerceAtMost(MAX_OUTPUT_TOKENS),
            stream = body["stream"]?.jsonPrimitive?.booleanOrNull == true,
        )
    }

    private fun text(value: JsonElement?): String = when (value) {
        null, is JsonNull -> ""
        is JsonPrimitive -> value.content
        is JsonArray -> value.joinToString("\n") { part ->
            val block = part.jsonObject
            require(block.string("type") == "text") { "Unsupported content block" }
            block.string("text").orEmpty()
        }
        else -> throw IllegalArgumentException("Unsupported content")
    }

    private fun userParts(value: JsonElement?): List<UIMessagePart> = when (value) {
        is JsonArray -> value.map { part ->
            val block = part.jsonObject
            when (block.string("type")) {
                "text" -> UIMessagePart.Text(block.string("text").orEmpty())
                "image_url" -> {
                    // Inline images only: the gateway never fetches URLs on behalf of the Linux side.
                    val url = requireNotNull(block.obj("image_url")?.string("url"))
                    require(INLINE_IMAGE.matches(url)) { "Only inline images are supported" }
                    UIMessagePart.Image(url)
                }
                else -> throw IllegalArgumentException("Unsupported user content block")
            }
        }
        else -> listOf(UIMessagePart.Text(text(value)))
    }

    private fun finishReason(result: TextGenerationResult): String = when {
        result.message.getTools().isNotEmpty() -> "tool_calls"
        result.finishReason in listOf("length", "max_tokens") -> "length"
        else -> "stop"
    }

    private fun content(result: TextGenerationResult): String =
        result.message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

    private fun usage(result: TextGenerationResult) = buildJsonObject {
        val prompt = result.usage?.promptTokens ?: 0
        val completion = result.usage?.completionTokens ?: 0
        put("prompt_tokens", prompt)
        put("completion_tokens", completion)
        put("total_tokens", prompt + completion)
    }

    private fun toolCalls(result: TextGenerationResult, withIndex: Boolean) = buildJsonArray {
        result.message.getTools().forEachIndexed { index, call ->
            add(buildJsonObject {
                if (withIndex) put("index", index)
                put("id", call.toolCallId)
                put("type", "function")
                put("function", buildJsonObject {
                    put("name", call.toolName)
                    put("arguments", call.input.ifBlank { "{}" })
                })
            })
        }
    }

    fun completion(result: TextGenerationResult, model: String): JsonObject {
        val text = content(result)
        val calls = toolCalls(result, withIndex = false)
        require(text.isNotEmpty() || calls.isNotEmpty()) { "The free model returned an empty response" }
        return buildJsonObject {
            put("id", "chatcmpl-${UUID.randomUUID()}")
            put("object", "chat.completion")
            put("created", System.currentTimeMillis() / 1000)
            put("model", model)
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("message", buildJsonObject {
                        put("role", "assistant")
                        if (text.isEmpty()) put("content", JsonNull) else put("content", text)
                        if (calls.isNotEmpty()) put("tool_calls", calls)
                    })
                    put("finish_reason", finishReason(result))
                })
            })
            put("usage", usage(result))
        }
    }

    /**
     * Server-sent events for clients that ask for `stream: true`. Upstream inference is one atomic response, so the
     * whole answer arrives in a few chunks at the end; incremental streaming is a recorded later improvement.
     */
    fun sse(result: TextGenerationResult, model: String): String {
        val text = content(result)
        val calls = toolCalls(result, withIndex = true)
        require(text.isNotEmpty() || calls.isNotEmpty()) { "The free model returned an empty response" }
        val id = "chatcmpl-${UUID.randomUUID()}"
        val created = System.currentTimeMillis() / 1000
        fun chunk(delta: JsonObject, finish: String?, withUsage: Boolean = false) = buildJsonObject {
            put("id", id)
            put("object", "chat.completion.chunk")
            put("created", created)
            put("model", model)
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("delta", delta)
                    if (finish == null) put("finish_reason", JsonNull) else put("finish_reason", finish)
                })
            })
            if (withUsage) put("usage", usage(result))
        }
        return buildString {
            fun event(data: JsonObject) = append("data: ").append(data.toString()).append("\n\n")
            event(chunk(buildJsonObject { put("role", "assistant"); put("content", text) }, null))
            if (calls.isNotEmpty()) event(chunk(buildJsonObject { put("tool_calls", calls) }, null))
            event(chunk(buildJsonObject {}, finishReason(result), withUsage = true))
            append("data: [DONE]\n\n")
        }
    }
}
