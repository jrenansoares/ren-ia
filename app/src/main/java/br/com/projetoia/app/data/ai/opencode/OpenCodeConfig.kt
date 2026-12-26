package br.com.projetoia.app.data.ai.opencode

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A model OpenCode may use: one route already approved and tool-verified by the app. */
internal data class OpenCodeModel(val id: String, val name: String, val contextLength: Int?, val maxOutputTokens: Int? = null)

/**
 * Configuration passed to OpenCode 1.19.6 through OPENCODE_CONFIG_CONTENT (never written to disk).
 * Field names follow the ProviderConfig / PermissionConfig types of @opencode-ai/sdk 1.19.6.
 */
internal object OpenCodeConfig {
    const val PROVIDER_ID = "ren"
    const val TOKEN_ENV = "REN_GATEWAY_TOKEN"
    private const val MAX_OUTPUT = 8_192

    /** The gateway answers only when the free model finishes (no incremental streaming yet). */
    const val REQUEST_TIMEOUT_MS = 300_000

    fun permissionObject(): JsonObject = buildJsonObject {
        put("read", "allow")
        put("glob", "allow")
        put("grep", "allow")
        put("list", "allow")
        put("todowrite", "allow")
        // Every change and every command goes through the chat's approval card (or the conversation's auto-approve).
        put("edit", "ask")
        put("bash", "ask")
        put("doom_loop", "ask")
        // Nothing outside the project, no network tools, no sub-agents, no skills, no free-form questions.
        put("external_directory", "deny")
        put("webfetch", "deny")
        put("websearch", "deny")
        put("task", "deny")
        put("skill", "deny")
        put("question", "deny")
        put("lsp", "deny")
    }

    fun permission(): String = permissionObject().toString()

    fun content(
        gatewayBaseUrl: String,
        models: List<OpenCodeModel>,
        smallModelId: String = models.firstOrNull()?.id.orEmpty(),
    ): String {
        require(models.isNotEmpty()) { "No approved tool-capable model" }
        require(gatewayBaseUrl.startsWith("http://127.0.0.1:")) { "Gateway must be on loopback" }
        val resolvedSmallModelId = smallModelId.ifBlank { models.first().id }
        require(models.any { it.id == resolvedSmallModelId }) { "small_model must be in approved models" }
        return buildJsonObject {
            put("\$schema", "https://opencode.ai/config.json")
            put("autoupdate", false)
            put("share", "disabled")
            put("snapshot", false)
            put("lsp", false)
            put("formatter", false)
            put("mcp", buildJsonObject {})
            put("plugin", buildJsonArray {})
            put("enabled_providers", buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(PROVIDER_ID)) })
            put("model", "$PROVIDER_ID/${models.first().id}")
            put("small_model", "$PROVIDER_ID/$resolvedSmallModelId")
            put("provider", buildJsonObject {
                put(PROVIDER_ID, buildJsonObject {
                    put("npm", "@ai-sdk/openai-compatible")
                    put("name", "Ren")
                    put("options", buildJsonObject {
                        put("baseURL", gatewayBaseUrl)
                        put("apiKey", "{env:$TOKEN_ENV}")
                        put("timeout", REQUEST_TIMEOUT_MS)
                        put("headerTimeout", REQUEST_TIMEOUT_MS)
                        put("chunkTimeout", REQUEST_TIMEOUT_MS)
                    })
                    put("models", buildJsonObject {
                        models.forEach { model ->
                            put(model.id, buildJsonObject {
                                put("name", model.name)
                                put("tool_call", true)
                                put("attachment", false)
                                put("temperature", true)
                                // Only a real, catalog-known context is announced.
                                // Unknown context never reaches OpenCode (programming
                                // routes require a known minimum), and no value is invented here.
                                val knownContext = requireNotNull(model.contextLength) {
                                    "OpenCode model without known context: ${model.id}"
                                }
                                require(knownContext > 0) { "OpenCode model with invalid context: ${model.id}" }
                                // Only a real, catalog-known output limit is announced;
                                // unknown output never becomes an invented number.
                                val knownOutput = requireNotNull(model.maxOutputTokens) {
                                    "OpenCode model without known output limit: ${model.id}"
                                }
                                require(knownOutput > 0) { "OpenCode model with invalid output limit: ${model.id}" }
                                put("limit", buildJsonObject {
                                    put("context", knownContext)
                                    put("output", knownOutput.coerceIn(1, MAX_OUTPUT))
                                })
                            })
                        }
                    })
                })
            })
            put("permission", permissionObject())
        }.toString()
    }
}
