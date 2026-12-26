package me.rerere.ai.provider

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
data class Model(
    val modelId: String = "",
    val displayName: String = "",
    val id: Uuid = Uuid.random(),
    val type: ModelType = ModelType.CHAT,
    // Null means that the provider catalog did not identify chat compatibility.
    val chatSupported: Boolean? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBodies: List<CustomBody> = emptyList(),
    val inputModalities: List<Modality> = listOf(Modality.TEXT),
    val outputModalities: List<Modality> = listOf(Modality.TEXT),
    val abilities: List<ModelAbility> = emptyList(),
    val tools: Set<BuiltInTools> = emptySet(),
    val providerOverwrite: ProviderSetting? = null,
    // Context window in tokens. Null means unknown: never invent a value.
    val contextLength: Int? = null,
    // True when contextLength came from the models.dev/registry prior, not
    // from this provider's catalog. A prior may rank chat routes, but it is
    // NOT catalog proof: Programming's known >=32k gate rejects it (spec:
    // "contexto de entrada conhecido >= 32_768"; absence stays absence).
    val contextLengthIsPrior: Boolean = false,
    // Maximum output tokens when the catalog reports it. Null means unknown.
    val maxOutputTokens: Int? = null,
    // Catalog pricing evidence, when the provider reports it. Null means unknown.
    val pricing: ModelPricing? = null,
)

/**
 * Pricing exactly as reported by a provider catalog, kept as decimal strings
 * so zero/positive comparisons never lose precision through Double.
 * Units are whatever the catalog uses (OpenRouter: USD per token); only the
 * sign matters for cost evidence, never an inferred total.
 */
@Serializable
data class ModelPricing(
    val prompt: String? = null,
    val completion: String? = null,
    val request: String? = null,
    val image: String? = null,
    val reasoning: String? = null,
    val cacheRead: String? = null,
    val cacheWrite: String? = null,
    /**
     * Every other pricing component the catalog reported, by raw field name.
     * An unknown positive component must never be dropped: it blocks any
     * zero-price confirmation exactly like a known one.
     */
    val other: Map<String, String> = emptyMap(),
) {
    /** Every reported component, in a stable order. */
    fun components(): List<String> =
        listOfNotNull(prompt, completion, request, image, reasoning, cacheRead, cacheWrite) +
            other.entries.sortedBy { it.key }.map { it.value }
}

@Serializable
enum class ModelType {
    CHAT,
    IMAGE,
    EMBEDDING,
}

@Serializable
enum class Modality {
    TEXT,
    IMAGE,
}

@Serializable
enum class ModelAbility {
    TOOL,
    REASONING,
}

// 模型(提供商)提供的内置工具选项
@Serializable
sealed class BuiltInTools {
    // https://ai.google.dev/gemini-api/docs/google-search?hl=zh-cn
    @Serializable
    @SerialName("search")
    data object Search : BuiltInTools()

    // https://ai.google.dev/gemini-api/docs/url-context?hl=zh-cn
    @Serializable
    @SerialName("url_context")
    data object UrlContext : BuiltInTools()

    @Serializable
    @SerialName("image_generation")
    data object ImageGeneration : BuiltInTools()
}
