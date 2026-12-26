package br.com.projetoia.app.data.ai

import java.io.File
import java.net.URI
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/**
 * Context-fit estimation for automatic routing (audit Alto 5).
 *
 * The raw estimate is chars/4, which systematically undercounts Portuguese
 * prose, code and JSON tool schemas (closer to 3-3.5 chars/token), so every
 * required-context figure carries a [CONTEXT_ESTIMATE_MARGIN_PERCENT] safety
 * margin on the estimated input, plus a reserved output allowance.
 *
 * Unknown-context semantics: a route whose context window is unknown
 * (`contextLength == null`) is never treated as infinite and never assigned
 * an invented size. Only Google/OpenRouter/Groq catalogs reliably report a
 * window, so blocking every unknown route emptied AUTO chat entirely
 * (NVIDIA/DeepSeek/OpenAI/Anthropic/Mistral never ranked, starter never
 * reached). Chat therefore admits an unknown (or prior-only) route for a
 * small request ([UNKNOWN_CONTEXT_SMALL_REQUEST_MAX_TOKENS]) ranked below
 * every catalog-known route that fits; above that floor unknown stays
 * blocked, unless the whole pool is empty only for unknown context, when
 * the best unknown route runs as a visibly-labelled last resort instead of
 * a dry error. Programming never gets either exception: its 32k gate
 * requires a catalog-known window, prior included as not-known.
 */
internal const val CONTEXT_ESTIMATE_MARGIN_PERCENT = 25

/** Chat requests at or below this proven minimum may use an unknown-context route (ranked last). */
internal const val UNKNOWN_CONTEXT_SMALL_REQUEST_MAX_TOKENS = 8_192

/**
 * Proven context-length failure: HTTP 413, or explicit context wording.
 * Generic 400/422 is not proof (schema/capability rejections look the
 * same with bodies discarded) and never earns a full-window floor.
 */
internal fun isProvenContextFailure(error: Throwable, httpStatus: Int?): Boolean {
    if (httpStatus == 413) return true
    var current: Throwable? = error
    while (current != null) {
        val message = current.message?.lowercase().orEmpty()
        if ("context_length" in message || "context length" in message ||
            "context window" in message || "maximum context" in message ||
            "context limit" in message || "too many tokens" in message ||
            "prompt is too long" in message || "input is too long" in message ||
            ("exceeds the maximum" in message && "token" in message)
        ) {
            return true
        }
        current = current.cause
    }
    return false
}

/** Output allowance reserved when the assistant sets no explicit maxTokens. */
internal const val DEFAULT_RESERVED_OUTPUT_TOKENS = 1_024

/** Output allowance reserved for a compression summary (sent with maxTokens=null). */
internal const val COMPRESSION_RESERVED_OUTPUT_TOKENS = 2_048

// Attachment allowances: the real token cost depends on the provider's
// media encoding / document inlining, which ranking cannot know. These are
// conservative per-part allowances, not measurements.
private const val IMAGE_ATTACHMENT_TOKENS = 1_024L
private const val AUDIO_ATTACHMENT_TOKENS = 1_024L
private const val VIDEO_ATTACHMENT_TOKENS = 2_048L
private const val DOCUMENT_ATTACHMENT_TOKENS = 4_096L
private const val TOOL_OUTPUT_MEDIA_TOKENS = 512L

/** Ceiling for OCR-text allowance derived from image file size. */
private const val OCR_TEXT_MAX_TOKENS = 8_192L

/** Local file size behind a file: attachment URL, when it exists. Stat only, never reads content. */
internal fun attachmentFileBytes(url: String): Long? = runCatching {
    val file = if (url.startsWith("file:")) File(URI(url)) else File(url)
    if (file.isFile) file.length().takeIf { it > 0L } else null
}.getOrNull()

/**
 * DocumentAsPromptTransformer inlines the whole extracted text, so a flat
 * allowance undercounts large documents badly. Estimate from the real file
 * size (bytes/4, conservative for extracted text) when available.
 */
internal fun documentAttachmentTokens(url: String, mime: String): Long {
    val bytes = attachmentFileBytes(url) ?: return DOCUMENT_ATTACHMENT_TOKENS
    val textExtracted = mime.startsWith("text/") || mime in setOf(
        "application/pdf",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "application/epub+zip",
        "application/json",
    )
    // Binary/archive attachments are summarized, not inlined.
    if (!textExtracted) return DOCUMENT_ATTACHMENT_TOKENS
    return maxOf(DOCUMENT_ATTACHMENT_TOKENS, (bytes + 3L) / 4L)
}

/**
 * OcrTransformer replaces the image with its full OCR text. Scale the
 * allowance with the real image size, capped: OCR text is far smaller
 * than the image bytes that produced it.
 */
internal fun imageAttachmentTokens(url: String): Long {
    val bytes = attachmentFileBytes(url) ?: return IMAGE_ATTACHMENT_TOKENS
    return maxOf(IMAGE_ATTACHMENT_TOKENS, minOf((bytes + 3L) / 4L, OCR_TEXT_MAX_TOKENS))
}

/** Raw chars/4 token estimate of message content, before the safety margin. */
internal fun estimateMessageTokensRaw(messages: List<UIMessage>): Long {
    var chars = 0L
    var mediaTokens = 0L
    messages.forEach { message ->
        // Per-message framing (role markers, separators) is real input too.
        chars += 16L
        message.parts.forEach { part ->
            when (part) {
                is UIMessagePart.Text -> chars += part.text.length
                is UIMessagePart.Reasoning -> chars += part.reasoning.length
                is UIMessagePart.Tool -> {
                    chars += part.toolName.length + part.input.length
                    part.output.forEach { out ->
                        when (out) {
                            is UIMessagePart.Text -> chars += out.text.length
                            else -> mediaTokens += TOOL_OUTPUT_MEDIA_TOKENS
                        }
                    }
                }
                is UIMessagePart.Image -> mediaTokens += imageAttachmentTokens(part.url)
                is UIMessagePart.Audio -> mediaTokens += AUDIO_ATTACHMENT_TOKENS
                is UIMessagePart.Video -> mediaTokens += VIDEO_ATTACHMENT_TOKENS
                is UIMessagePart.Document -> mediaTokens += documentAttachmentTokens(part.url, part.mime)
                is UIMessagePart.ServerTool -> chars += part.toolName.length + 128L
                else -> Unit
            }
        }
    }
    return (chars + 3L) / 4L + mediaTokens
}

/** Raw chars/4 estimate of declared tool definitions (name, description, JSON schema). */
internal fun estimateToolDefinitionTokensRaw(tools: List<Tool>): Long {
    var chars = 0L
    tools.forEach { tool ->
        chars += tool.name.length + tool.description.length + 32L
        val schema = runCatching { tool.parameters() }.getOrNull()
        if (schema is InputSchema.Obj) {
            chars += schema.properties.toString().length
            schema.required?.forEach { chars += it.length + 4L }
        }
    }
    return (chars + 3L) / 4L + tools.size * 24L
}

/**
 * Raw estimate of tool system prompts (skills inject theirs here). They are
 * part of the real system message, so ranking/failover must count them,
 * not just tool definitions.
 */
internal fun estimateToolSystemPromptTokensRaw(tools: List<Tool>, model: Model, messages: List<UIMessage>): Long {
    var chars = 0L
    tools.forEach { tool ->
        chars += runCatching { tool.systemPrompt(model, messages) }.getOrDefault("").length
    }
    return (chars + 3L) / 4L
}

/** Applies the safety margin to a raw input estimate, rounding up. */
internal fun estimateInputTokensWithMargin(rawInputTokens: Long): Int {
    val raw = rawInputTokens.coerceAtLeast(0L)
    val margined = (raw * (100L + CONTEXT_ESTIMATE_MARGIN_PERCENT) + 99L) / 100L
    return margined.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

/**
 * Proven minimum context window for one automatic request: estimated input
 * (history + system + tool definitions + attachments) with the safety
 * margin, plus the reserved output allowance.
 */
internal fun requiredContextTokens(rawInputTokens: Long, reservedOutputTokens: Int): Int {
    val total = estimateInputTokensWithMargin(rawInputTokens).toLong() +
        reservedOutputTokens.coerceAtLeast(0).toLong()
    return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

/**
 * Proven minimum context for a compression request: the real request being
 * compressed (system prompt + history + attachments, already transformed),
 * the compression instruction and the declared tool definitions, with the
 * safety margin and a summary output allowance. Compression therefore ranks
 * with the context it actually has to fit, never as a context-free SIMPLE
 * request.
 */
internal fun compressionRequiredContextTokens(
    requestMessages: List<UIMessage>,
    compressPrompt: String,
    tools: List<Tool>,
): Int = requiredContextTokens(
    estimateMessageTokensRaw(requestMessages) +
        (compressPrompt.length + 3L) / 4L +
        estimateToolDefinitionTokensRaw(tools),
    COMPRESSION_RESERVED_OUTPUT_TOKENS,
)

/**
 * Whether this turn will actually declare tools to the model, mirroring
 * ChatToolFactory.createTools: memory, external web search, local tools,
 * recent-chats, workspace, skills and MCP all add tool definitions, so a
 * route without tool capability cannot serve the turn. Web search counts
 * even if some models offer it built-in: ranking is model-agnostic and a
 * route without built-in search receives the external search tools.
 */
internal fun chatTurnNeedsTools(
    enableMemory: Boolean,
    enableWebSearch: Boolean,
    localToolCount: Int,
    enableRecentChatsReference: Boolean,
    hasWorkspace: Boolean,
    enabledSkillCount: Int,
    mcpServerCount: Int,
): Boolean =
    enableMemory || enableWebSearch || localToolCount > 0 || enableRecentChatsReference ||
        hasWorkspace || enabledSkillCount > 0 || mcpServerCount > 0

// Pre-model tool-definition allowance. Ranking runs before a model is
// chosen, so the exact tool list (which depends on the model, e.g. built-in
// search) does not exist yet; each active source contributes its known tool
// count at a conservative per-tool allowance instead of pretending the
// definitions are free.
private const val TOOL_DEFINITION_ALLOWANCE_TOKENS = 320L
private const val MEMORY_TOOL_COUNT = 6
private const val SEARCH_TOOL_COUNT = 2
private const val RECENT_CHATS_TOOL_COUNT = 2
private const val WORKSPACE_TOOL_COUNT = 8
private const val SKILL_TOOL_COUNT = 1
private const val SKILL_SYSTEM_PROMPT_ALLOWANCE_TOKENS = 256L
private const val MCP_TOOLS_PER_SERVER_ALLOWANCE = 4
private const val PROMPT_INJECTION_ALLOWANCE_TOKENS = 256L

internal fun estimatedToolAndInjectionAllowanceTokens(
    enableMemory: Boolean,
    enableWebSearch: Boolean,
    localToolCount: Int,
    enableRecentChatsReference: Boolean,
    hasWorkspace: Boolean,
    enabledSkillCount: Int,
    mcpServerCount: Int,
    promptInjectionCount: Int,
    /** Real injected content chars when known (lorebook/mode-injection); 0 = fall back to per-injection allowance. */
    promptInjectionContentChars: Long = 0L,
): Long {
    var toolCount = localToolCount.coerceAtLeast(0)
    if (enableMemory) toolCount += MEMORY_TOOL_COUNT
    if (enableWebSearch) toolCount += SEARCH_TOOL_COUNT
    if (enableRecentChatsReference) toolCount += RECENT_CHATS_TOOL_COUNT
    if (hasWorkspace) toolCount += WORKSPACE_TOOL_COUNT
    if (enabledSkillCount > 0) toolCount += SKILL_TOOL_COUNT
    toolCount += mcpServerCount.coerceAtLeast(0) * MCP_TOOLS_PER_SERVER_ALLOWANCE
    val injectionTokens = if (promptInjectionContentChars > 0L) {
        (promptInjectionContentChars + 3L) / 4L
    } else {
        promptInjectionCount.coerceAtLeast(0) * PROMPT_INJECTION_ALLOWANCE_TOKENS
    }
    return toolCount * TOOL_DEFINITION_ALLOWANCE_TOKENS +
        enabledSkillCount.coerceAtLeast(0) * SKILL_SYSTEM_PROMPT_ALLOWANCE_TOKENS +
        injectionTokens
}
