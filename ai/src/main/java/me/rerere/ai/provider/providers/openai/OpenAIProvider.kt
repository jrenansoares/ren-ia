package me.rerere.ai.provider.providers.openai

import me.rerere.ai.provider.providerHttpException

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.provider.EmbeddingGenerationParams
import me.rerere.ai.provider.EmbeddingGenerationResult
import me.rerere.ai.provider.ImageEditParams
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderQuota
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.catalogChatSupport
import me.rerere.ai.provider.runQuotaQuery
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.common.http.await
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import me.rerere.common.android.ProviderLog as Log

private const val TAG = "OpenAIProvider"

class OpenAIProvider(
    private val client: OkHttpClient,
    context: Context? = null
) : Provider<ProviderSetting.OpenAI> {
    private val keyRoulette = if (context != null) KeyRoulette.lru(context) else KeyRoulette.default()

    private val chatCompletionsAPI = ChatCompletionsAPI(client = client, keyRoulette = keyRoulette)
    private val responseAPI = ResponseAPI(client = client, keyRoulette = keyRoulette)

    private fun resolveModelsUrl(baseUrl: String): String {
        val trimmed = baseUrl.trimEnd('/')
        val parsed = trimmed.toHttpUrlOrNull()
        if (parsed != null &&
            parsed.scheme == "https" &&
            parsed.host.equals("text.pollinations.ai", ignoreCase = true) &&
            (parsed.encodedPath == "/openai/v1" || parsed.encodedPath == "/openai")
        ) {
            return "https://text.pollinations.ai/models"
        }
        return "$trimmed/models"
    }

    override suspend fun listModels(providerSetting: ProviderSetting.OpenAI): List<Model> =
        withContext(Dispatchers.IO) {
            val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString()).trim()
            val request = Request.Builder()
                .url(resolveModelsUrl(providerSetting.baseUrl))
                .headers(providerSetting.mergeCustomHeaders())
                .apply {
                    if (key.isNotBlank()) addHeader("Authorization", "Bearer $key")
                }
                .get()
                .build()

            val response = client.newCall(request).await()
            if (!response.isSuccessful) {
                throw response.providerHttpException()
            }

            val bodyStr = response.body?.string() ?: ""
            val root = json.parseToJsonElement(bodyStr)
            val data = when (root) {
                is JsonArray -> root
                is JsonObject -> (root["data"] as? JsonArray)
                    ?: (root["models"] as? JsonArray)
                    ?: error("Invalid model catalog")
                else -> error("Invalid model catalog")
            }

            data.mapNotNull { modelJson ->
                val modelObj = modelJson as? JsonObject ?: return@mapNotNull null
                val id = modelObj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: modelObj["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val displayName = modelObj["name"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() && it != id }
                    ?: id
                val topProvider = modelObj["top_provider"] as? JsonObject
                fun positiveInt(vararg values: kotlinx.serialization.json.JsonElement?): Int? =
                    values.firstNotNullOfOrNull { it?.jsonPrimitive?.intOrNull?.takeIf { value -> value > 0 } }
                // Unknown stays unknown (null); a catalog without limits must not invent 1M.
                val contextLength = positiveInt(
                    modelObj["context_length"],
                    modelObj["context_window"],
                    modelObj["max_context_length"],
                    modelObj["max_model_len"],
                    topProvider?.get("context_length"),
                    topProvider?.get("max_context_length"),
                )
                val maxOutputTokens = positiveInt(
                    modelObj["max_completion_tokens"],
                    modelObj["max_output_tokens"],
                    topProvider?.get("max_completion_tokens"),
                    topProvider?.get("max_output_tokens"),
                )
                val pricingObj = modelObj["pricing"] as? JsonObject
                val pricing = pricingObj?.let { obj ->
                    val knownNames = setOf(
                        "prompt", "input", "completion", "output", "request", "image",
                        "reasoning", "internal_reasoning",
                        "input_cache_read", "cache_read", "input_cache_write", "cache_write",
                    )
                    // Preserve every other reported component verbatim. A
                    // positive (or unreadable) unknown charge must block a
                    // zero-price confirmation, never vanish in parsing.
                    val other = obj.entries
                        .filter { (name, _) -> name !in knownNames }
                        .associate { (name, value) ->
                            name to ((value as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
                                ?: value.toString())
                        }.toMutableMap()
                    // Aliases of one component (prompt/input, completion/
                    // output, ...) must agree. A divergent alias is kept in
                    // `other` under its own name: if it is positive or
                    // unreadable it blocks zero-price confirmation instead
                    // of being silently discarded behind a zero canonical.
                    fun price(vararg names: String): String? {
                        val reported = names.mapNotNull { name ->
                            obj[name]?.let { element ->
                                name to ((element as? JsonPrimitive)?.contentOrNull?.trim()
                                    ?.takeIf { it.isNotEmpty() } ?: element.toString())
                            }
                        }
                        val canonical = reported.firstOrNull() ?: return null
                        val canonicalValue = canonical.second.toBigDecimalOrNull()
                        reported.drop(1).forEach { (name, value) ->
                            val aliasValue = value.toBigDecimalOrNull()
                            val agrees = canonicalValue != null && aliasValue != null &&
                                canonicalValue.compareTo(aliasValue) == 0
                            if (!agrees) other[name] = value
                        }
                        return canonical.second
                    }
                    me.rerere.ai.provider.ModelPricing(
                        prompt = price("prompt", "input"),
                        completion = price("completion", "output"),
                        request = price("request"),
                        image = price("image"),
                        reasoning = price("reasoning", "internal_reasoning"),
                        cacheRead = price("input_cache_read", "cache_read"),
                        cacheWrite = price("input_cache_write", "cache_write"),
                        other = other,
                    ).takeIf { snapshot -> snapshot.components().isNotEmpty() }
                }

                val supportedParams = (modelObj["supported_parameters"] as? JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull?.lowercase() }
                    ?.toSet()
                    .orEmpty()
                val abilities = buildList {
                    if ("tools" in supportedParams ||
                        modelObj["tools"]?.jsonPrimitive?.booleanOrNull == true ||
                        modelObj["supports_function_calling"]?.jsonPrimitive?.booleanOrNull == true
                    ) {
                        add(ModelAbility.TOOL)
                    }
                    if ("reasoning" in supportedParams ||
                        "include_reasoning" in supportedParams ||
                        modelObj["reasoning"]?.jsonPrimitive?.booleanOrNull == true
                    ) {
                        add(ModelAbility.REASONING)
                    }
                }

                val architecture = modelObj["architecture"] as? JsonObject
                val rawInputs = ((architecture?.get("input_modalities") ?: modelObj["input_modalities"]) as? JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull?.lowercase() }
                    .orEmpty()
                val rawOutputs = ((architecture?.get("output_modalities") ?: modelObj["output_modalities"]) as? JsonArray)
                    ?.mapNotNull { it.jsonPrimitive.contentOrNull?.lowercase() }
                    .orEmpty()
                val hasVision = "image" in rawInputs || modelObj["vision"]?.jsonPrimitive?.booleanOrNull == true
                val inputModalities = buildList {
                    if (rawInputs.isEmpty() || "text" in rawInputs) add(Modality.TEXT)
                    if (hasVision) add(Modality.IMAGE)
                }.ifEmpty { listOf(Modality.TEXT) }
                val outputModalities = buildList {
                    if (rawOutputs.isEmpty() || "text" in rawOutputs) add(Modality.TEXT)
                    if ("image" in rawOutputs) add(Modality.IMAGE)
                }.ifEmpty { listOf(Modality.TEXT) }

                Model(
                    modelId = id,
                    displayName = displayName,
                    chatSupported = catalogChatSupport(modelObj),
                    contextLength = contextLength,
                    maxOutputTokens = maxOutputTokens,
                    pricing = pricing,
                    abilities = abilities,
                    inputModalities = inputModalities,
                    outputModalities = outputModalities,
                )
            }
        }

    override suspend fun getQuota(providerSetting: ProviderSetting.OpenAI): ProviderQuota? =
        client.runQuotaQuery(providerSetting) {
            keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString())
        }

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): Flow<StreamChunk> = if (providerSetting.useResponseApi) {
        responseAPI.streamText(
            providerSetting = providerSetting,
            messages = messages,
            params = params
        )
    } else {
        chatCompletionsAPI.streamText(
            providerSetting = providerSetting,
            messages = messages,
            params = params
        )
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): TextGenerationResult = if (providerSetting.useResponseApi) {
        responseAPI.generateText(
            providerSetting = providerSetting,
            messages = messages,
            params = params
        )
    } else {
        chatCompletionsAPI.generateText(
            providerSetting = providerSetting,
            messages = messages,
            params = params
        )
    }

    override suspend fun generateEmbedding(
        providerSetting: ProviderSetting.OpenAI,
        params: EmbeddingGenerationParams
    ): EmbeddingGenerationResult = withContext(Dispatchers.IO) {
        require(params.input.isNotEmpty()) { "Embedding input cannot be empty" }

        val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString())
        val requestBody = json.encodeToString(
            buildJsonObject {
                put("model", params.model.modelId)
                if (params.input.size == 1) {
                    put("input", params.input.first())
                } else {
                    putJsonArray("input") {
                        params.input.forEach { add(JsonPrimitive(it)) }
                    }
                }
                params.dimensions?.let { put("dimensions", it) }
            }.mergeCustomBody(params.customBody)
        )

        val request = Request.Builder()
            .url("${providerSetting.baseUrl}/embeddings")
            .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
            .addHeader("Authorization", "Bearer $key")
            .addHeader("Content-Type", "application/json")
            .post(requestBody.toRequestBody("application/json".toMediaType()))
            .build()

        val response = client.newCall(request).await()
        if (!response.isSuccessful) {
            error("Failed to generate embedding: ${response.code} ${response.body?.string()}")
        }

        val bodyStr = response.body?.string() ?: ""
        val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
        val data = bodyJson["data"]?.jsonArray ?: error("No data in response")
        val model = bodyJson["model"]?.jsonPrimitive?.contentOrNull ?: params.model.modelId

        val embeddings = data.map { embeddingJson ->
            val embeddingArray = embeddingJson.jsonObject["embedding"]?.jsonArray
                ?: error("No embedding in response")
            embeddingArray.map { it.jsonPrimitive.content.toFloat() }
        }

        EmbeddingGenerationResult(
            model = model,
            embeddings = embeddings
        )
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams
    ): Flow<ImageGenerationItem> = flow {
        require(providerSetting is ProviderSetting.OpenAI) {
            "Expected OpenAI provider setting"
        }

        val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString())

        val requestBody = json.encodeToString(
            buildJsonObject {
                put("model", params.model.modelId)
                put("prompt", params.prompt)
                put("n", params.numOfImages)

                // 只匹配 x.ai 本身及其子域名，避免 "xxx-max.ai" 之类的中转域名被误判
                val host = providerSetting.baseUrl.toHttpUrlOrNull()?.host?.lowercase()
                val isGrok = host == "x.ai" || host?.endsWith(".x.ai") == true ||
                    params.model.modelId.contains("grok", ignoreCase = true)

                if (params.size.isNotBlank() && !params.size.equals("auto", ignoreCase = true) && !isGrok) {
                    put("size", params.size)
                }
            }
                .mergeCustomBody(params.customBody)
        )


        val request = Request.Builder()
            .url("${providerSetting.baseUrl}/images/generations")
            .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
            .addHeader("Authorization", "Bearer $key")
            .addHeader("Content-Type", "application/json")
            .post(requestBody.toRequestBody("application/json".toMediaType()))
            .configureReferHeaders(providerSetting.baseUrl)
            .build()

        val items = withContext(Dispatchers.IO) {
            val response = client.newCall(request).await()
            if (!response.isSuccessful) {
                error("Failed to generate image: ${response.code} ${response.body?.string()}")
            }
            parseImageResponse(response.body.string())
        }

        items.forEach { emit(it) }
    }

    override suspend fun editImage(
        providerSetting: ProviderSetting,
        params: ImageEditParams
    ): Flow<ImageGenerationItem> = flow {
        require(providerSetting is ProviderSetting.OpenAI) {
            "Expected OpenAI provider setting"
        }
        require(params.images.isNotEmpty()) {
            "At least one image is required"
        }

        val key = keyRoulette.next(providerSetting.apiKey, providerSetting.id.toString())

        // OpenRouter 没有 /images/edits，参考图通过图像生成接口的 input_references 传入
        if (providerSetting.baseUrl.toHttpUrlOrNull()?.host?.lowercase() == "openrouter.ai") {
            editImageWithInputReferences(providerSetting, params, key).forEach { emit(it) }
            return@flow
        }

        val bodyBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", params.model.modelId)
            .addFormDataPart("prompt", params.prompt)
            .addFormDataPart("n", params.numOfImages.toString())
        if (params.size.isNotBlank()) {
            bodyBuilder.addFormDataPart("size", params.size)
        }

        val imageFieldName = if (params.images.size == 1) "image" else "image[]"
        params.images.forEach { path ->
            val imageFile = File(path)
            require(imageFile.exists()) {
                "Image file does not exist: $path"
            }
            require(imageFile.extension.lowercase() in SUPPORTED_EDIT_IMAGE_EXTENSIONS) {
                "Unsupported image file type for OpenAI edit: ${imageFile.extension}"
            }
            bodyBuilder.addFormDataPart(
                imageFieldName,
                imageFile.name,
                imageFile.asRequestBody(imageFile.imageMediaType().toMediaType())
            )
        }

        params.customBody.forEach { customBody ->
            val value = when (val element = customBody.value) {
                is JsonPrimitive -> element.contentOrNull ?: element.toString()
                else -> element.toString()
            }
            bodyBuilder.addFormDataPart(customBody.key, value)
        }

        val request = Request.Builder()
            .url("${providerSetting.baseUrl}/images/edits")
            .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
            .addHeader("Authorization", "Bearer $key")
            .post(bodyBuilder.build())
            .configureReferHeaders(providerSetting.baseUrl)
            .build()

        val items = withContext(Dispatchers.IO) {
            val response = client.newCall(request).await()
            if (!response.isSuccessful) {
                error("Failed to edit image: ${response.code} ${response.body?.string()}")
            }
            parseImageResponse(response.body.string())
        }

        items.forEach { emit(it) }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun editImageWithInputReferences(
        providerSetting: ProviderSetting.OpenAI,
        params: ImageEditParams,
        key: String,
    ): List<ImageGenerationItem> = withContext(Dispatchers.IO) {
        val requestBody = json.encodeToString(
            buildJsonObject {
                put("model", params.model.modelId)
                put("prompt", params.prompt)
                put("n", params.numOfImages)
                if (params.size.isNotBlank() && !params.size.equals("auto", ignoreCase = true)) {
                    put("size", params.size)
                }
                putJsonArray("input_references") {
                    params.images.forEach { path ->
                        val imageFile = File(path)
                        require(imageFile.exists()) {
                            "Image file does not exist: $path"
                        }
                        addJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") {
                                put(
                                    "url",
                                    "data:${imageFile.imageMediaType()};base64,${Base64.encode(imageFile.readBytes())}"
                                )
                            }
                        }
                    }
                }
            }
                .mergeCustomBody(params.customBody)
        )

        val request = Request.Builder()
            .url("${providerSetting.baseUrl}/images/generations")
            .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
            .addHeader("Authorization", "Bearer $key")
            .addHeader("Content-Type", "application/json")
            .post(requestBody.toRequestBody("application/json".toMediaType()))
            .configureReferHeaders(providerSetting.baseUrl)
            .build()

        val response = client.newCall(request).await()
        if (!response.isSuccessful) {
            error("Failed to edit image: ${response.code} ${response.body?.string()}")
        }
        parseImageResponse(response.body.string())
    }

    private suspend fun parseImageResponse(bodyStr: String): List<ImageGenerationItem> {
        val body = json.parseToJsonElement(bodyStr).jsonObject
        val defaultFormat = body["output_format"]?.jsonPrimitive?.contentOrNull ?: "png"
        val data = body["data"]?.jsonArray ?: error("No data in image response")
        return data.map { element ->
            val obj = element.jsonObject
            val b64Json = obj["b64_json"]?.jsonPrimitive?.contentOrNull
            if (b64Json != null) {
                val outputFormat = obj["output_format"]?.jsonPrimitive?.contentOrNull ?: defaultFormat
                ImageGenerationItem(
                    data = b64Json,
                    mimeType = outputFormat.toImageMimeType(),
                )
            } else {
                val url = obj["url"]?.jsonPrimitive?.contentOrNull
                    ?: error("No b64_json or url in image response")
                downloadImageAsBase64(url)
            }
        }
    }

    @OptIn(ExperimentalEncodingApi::class)
    private suspend fun downloadImageAsBase64(url: String): ImageGenerationItem {
        val request = Request.Builder()
            .url(url)
            .get()
            .build()

        val response = client.newCall(request).await()
        if (!response.isSuccessful) {
            error("Failed to download generated image: ${response.code} ${response.body.string()}")
        }

        val body = response.body
        val mimeType = body.contentType()?.toString() ?: "image/png"
        val base64 = Base64.encode(body.bytes())

        return ImageGenerationItem(
            data = base64,
            mimeType = mimeType
        )
    }

    private fun File.imageMediaType(): String = when (extension.lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        else -> "image/png"
    }

    private fun String.toImageMimeType(): String = when (lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        else -> "image/png"
    }

    companion object {
        private val SUPPORTED_EDIT_IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")
    }
}
