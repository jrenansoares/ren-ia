package br.com.projetoia.app.data.ai

import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.supportsConversation
import me.rerere.ai.ui.UIMessage
import kotlinx.serialization.json.Json
import br.com.projetoia.app.data.datastore.Settings
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

private val probeJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

@Serializable
enum class ModelCheckStatus {
    OK, TIMEOUT, AUTH_ERROR, QUOTA, UNAVAILABLE, NETWORK, EMPTY, INVALID_REPLY, CONFIGURATION, ERROR, BLOCKED_AUTH, BLOCKED_QUOTA,
}

@Serializable
data class ModelCheck(
    val providerId: Uuid,
    val modelId: Uuid,
    val fingerprint: String,
    val checkedAt: Long,
    val durationMs: Long,
    val status: ModelCheckStatus,
    val toolsVerified: Boolean = false,
    /** HTTP status and exception type only; never persist raw provider bodies or request data. */
    val httpStatus: Int? = null,
    val failureType: String? = null,
    val toolStatus: ModelCheckStatus? = null,
    val toolHttpStatus: Int? = null,
    val toolFailureType: String? = null,
    /** Logical credential this check belongs to. Empty only in legacy records. */
    val credentialId: String = "",
)

@Serializable
data class ModelCostAcknowledgement(
    val providerId: Uuid,
    val modelId: Uuid,
    val fingerprint: String,
)

/**
 * Route fingerprint: endpoint, API mode, credential and model id only.
 * Renaming the provider/model or updating catalog metadata (context, pricing,
 * abilities) does not invalidate a check; changing key or endpoint does.
 */
internal fun modelCheckFingerprint(provider: ProviderSetting, model: Model): String =
    routeFingerprint(provider, model)

/** Pre-Fase-0 fingerprint, only to recognize legacy records during migration. */
internal fun legacyModelCheckFingerprint(provider: ProviderSetting, model: Model): String =
    MessageDigest.getInstance("SHA-256").digest(
        probeJson.encodeToString<ProviderSetting>(provider.copyProvider(models = listOf(model))).toByteArray(),
    ).joinToString("") { "%02x".format(it) }

internal fun Settings.modelCheck(provider: ProviderSetting, model: Model): ModelCheck? {
    // Single-credential copies match exactly; a full multi-key provider
    // matches any of its credentials (provider-level UI), never just the first.
    val credentials = provider.resolvedCredentials()
    return freeRouter.modelChecks.lastOrNull { check ->
        check.providerId == provider.id && check.modelId == model.id && when {
            check.credentialId.isNotEmpty() ->
                credentials.any { credential ->
                    credential.credentialId == check.credentialId &&
                        check.fingerprint == modelCheckFingerprint(credential.provider, model)
                }
            // Legacy checks were made with an unknown key from the field, so
            // they only carry over when there is exactly one credential.
            else -> credentials.size == 1 &&
                check.fingerprint == legacyModelCheckFingerprint(provider, model)
        }
    }
}

internal fun Settings.hasPassedModelCheck(provider: ProviderSetting, model: Model): Boolean =
    modelCheck(provider, model)?.status == ModelCheckStatus.OK

/**
 * Compatibility view for UI labels: some consent exists for this route.
 * Routing itself checks the exact scope (PROBE, CHAT or PROGRAMMING).
 */
internal fun Settings.hasCostAcknowledged(provider: ProviderSetting, model: Model): Boolean =
    hasProbeConsent(provider, model) || hasChatConsent(provider, model)

internal fun isPollinationsAnonymousProvider(provider: ProviderSetting): Boolean {
    val api = provider as? ProviderSetting.OpenAI ?: return false
    val url = runCatching { URI(api.baseUrl) }.getOrNull() ?: return false
    return url.scheme == "https" && url.host == "text.pollinations.ai" &&
        url.port in listOf(-1, 443) && url.userInfo == null && url.rawQuery == null && url.rawFragment == null &&
        url.path.trimEnd('/') == "/openai/v1" && !api.useResponseApi && api.chatCompletionsPath == "/chat/completions" &&
        api.customHeaders.isEmpty()
}


/** Unknown catalog entries may be explicitly checked. Known non-chat or overridden models stay out. */
internal fun canProbeModel(provider: ProviderSetting, model: Model): Boolean =
    provider.enabled && model.chatSupported != false && model.copy(chatSupported = true).supportsConversation() &&
        model.providerOverwrite == null && model.customBodies.isEmpty() && model.tools.isEmpty() &&
        when (provider) {
            is ProviderSetting.ApiKey -> provider.apiKey.isNotBlank() || isPollinationsAnonymousProvider(provider)
            is ProviderSetting.Account -> provider.credential != null
        }

/**
 * The default batch never contacts a provider whose price is unknown.
 * Confirmed means readable zero pricing on the official OpenRouter endpoint,
 * or the keyless Pollinations starter. A ":free" name alone confirms nothing.
 */
internal fun Settings.isConfirmedFreeProbe(provider: ProviderSetting, model: Model): Boolean {
    if (!canProbeModel(provider, model)) return false
    if (model.customHeaders.isNotEmpty()) return false
    return costState(provider, model) in setOf(CostState.ZERO_PRICE_CONFIRMED, CostState.KEYLESS_LIMITED)
}

/** Structural variant without settings: only the keyless starter is confirmable. */
internal fun isConfirmedFreeProbe(provider: ProviderSetting, model: Model): Boolean =
    canProbeModel(provider, model) && model.customHeaders.isEmpty() &&
        isPollinationsAnonymousProvider(provider) && model.modelId in setOf("openai-fast", "openai")

internal fun modelCheckFailure(error: Throwable): ModelCheckStatus = when (routingFailureCode(error)) {
    400, 422 -> ModelCheckStatus.CONFIGURATION
    401, 403 -> ModelCheckStatus.AUTH_ERROR
    402, 429 -> ModelCheckStatus.QUOTA
    404 -> ModelCheckStatus.UNAVAILABLE
    408, 504 -> ModelCheckStatus.TIMEOUT
    500, 502, 503 -> ModelCheckStatus.UNAVAILABLE
    else -> if (error is java.net.SocketTimeoutException) ModelCheckStatus.TIMEOUT else if (error is IOException) ModelCheckStatus.NETWORK else ModelCheckStatus.ERROR
}

/** Two short checks; tool calls are validated locally and never executed. */
internal class ModelProbe(
    private val resolve: (ProviderSetting) -> Provider<ProviderSetting>,
    private val timeoutMs: Long = 20_000,
    private val now: () -> Long = System::currentTimeMillis,
    private val nonce: () -> String = { Uuid.random().toString() },
) {
    suspend fun check(provider: ProviderSetting, model: Model): ModelCheck {
        val started = TimeSource.Monotonic.markNow()
        fun result(
            status: ModelCheckStatus,
            tools: Boolean = false,
            httpStatus: Int? = null,
            failureType: String? = null,
            toolStatus: ModelCheckStatus? = null,
            toolHttpStatus: Int? = null,
            toolFailureType: String? = null,
        ) = ModelCheck(
            provider.id, model.id, modelCheckFingerprint(provider, model), now(),
            started.elapsedNow().inWholeMilliseconds, status, tools, httpStatus,
            failureType?.takeIf { value -> value.length in 1..80 && value.all { it.isLetterOrDigit() || it == '_' || it == '$' } },
            toolStatus, toolHttpStatus,
            toolFailureType?.takeIf { value -> value.length in 1..80 && value.all { it.isLetterOrDigit() || it == '_' || it == '$' } },
            credentialId = provider.resolvedCredentials().firstOrNull()?.credentialId.orEmpty(),
        )
        if (!canProbeModel(provider, model)) return result(ModelCheckStatus.CONFIGURATION)
        val token = nonce()
        val a = 17 + (token.hashCode().toLong().let { if (it < 0) -it else it } % 70).toInt()
        val b = 29
        val probeTool = Tool(
            name = "connection_probe",
            description = "A harmless connection check. Return the supplied token and sum. Nothing will be executed.",
            parameters = {
                InputSchema.Obj(buildJsonObject {
                    putJsonObject("token") { put("type", "string") }
                    putJsonObject("sum") { put("type", "integer") }
                }, required = listOf("token", "sum"))
            },
            execute = { error("Probe tools are never executed") },
        )
        val prompt = "Compute $a + $b. Reply with exactly '$token|SUM', replacing SUM with the integer result."
        return try {
            val providerClient = resolve(provider)
            val reply = withTimeoutOrNull(timeoutMs) {
                providerClient.generateText(
                    provider,
                    listOf(UIMessage.user(prompt)),
                    TextGenerationParams(
                        model = model,
                        maxTokens = 1024,
                        tools = emptyList(),
                        customHeaders = model.customHeaders,
                        customBody = emptyList(),
                    ),
                )
            } ?: return result(ModelCheckStatus.TIMEOUT)
            val calls = reply.message.getTools()
            val textValid = calls.isEmpty() && reply.message.toText().let { text ->
                    Regex("(?s).*${Regex.escape(token)}\\s*(?:[|:=]\\s*|\\s+)${a + b}(?:\\D|$).*").matches(text)
            }
            if (!textValid) return result(if (reply.message.toText().isBlank()) ModelCheckStatus.EMPTY else ModelCheckStatus.INVALID_REPLY)

            // Tool support is tested independently so a text-capable model remains available to normal chat.
            var toolHttpStatus: Int? = null
            var toolFailureType: String? = null
            val toolStatus = try {
                val toolReply = withTimeoutOrNull(timeoutMs) {
                    providerClient.generateText(
                        provider,
                        listOf(UIMessage.user("Call connection_probe exactly once with token '$token' and sum equal to $a + $b. Do not write text.")),
                        TextGenerationParams(
                            model = model.copy(abilities = (model.abilities + ModelAbility.TOOL).distinct()),
                            maxTokens = 1024,
                            tools = listOf(probeTool),
                            customHeaders = model.customHeaders,
                            customBody = if (isOfficialOpenRouterEndpoint(provider)) listOf(
                                CustomBody("provider", buildJsonObject { put("require_parameters", true) }),
                            ) else emptyList(),
                        ),
                    )
                }
                val toolCalls = toolReply?.message?.getTools().orEmpty()
                val validTool = toolCalls.size == 1 && toolCalls.single().toolName == probeTool.name &&
                    runCatching {
                        val args = probeJson.parseToJsonElement(toolCalls.single().input).jsonObject
                        args.keys == setOf("token", "sum") && args["token"]?.jsonPrimitive?.contentOrNull == token &&
                            args["sum"]?.jsonPrimitive?.intOrNull == a + b
                    }.getOrDefault(false)
                when {
                    toolReply == null -> ModelCheckStatus.TIMEOUT
                    validTool -> ModelCheckStatus.OK
                    toolCalls.isEmpty() && toolReply.message.toText().isBlank() -> ModelCheckStatus.EMPTY
                    else -> ModelCheckStatus.INVALID_REPLY
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                toolHttpStatus = routingFailureCode(failure)
                toolFailureType = failure.javaClass.simpleName
                modelCheckFailure(failure)
            }
            result(
                ModelCheckStatus.OK,
                tools = toolStatus == ModelCheckStatus.OK,
                toolStatus = toolStatus,
                toolHttpStatus = toolHttpStatus,
                toolFailureType = toolFailureType,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            result(
                modelCheckFailure(failure),
                httpStatus = routingFailureCode(failure),
                failureType = failure.javaClass.simpleName,
            )
        }
    }
}

/** Record a result only if the original provider credentials and model configuration still match. */
internal fun Settings.recordModelCheck(check: ModelCheck): Settings {
    val provider = providers.firstOrNull { it.id == check.providerId } ?: return this
    val model = provider.models.firstOrNull { it.id == check.modelId } ?: return this
    val credential = provider.resolvedCredentials().firstOrNull {
        check.credentialId.isEmpty() || it.credentialId == check.credentialId
    } ?: return this
    val fingerprintMatches = check.fingerprint == modelCheckFingerprint(credential.provider, model) ||
        (check.credentialId.isEmpty() && provider.resolvedCredentials().size == 1 &&
            check.fingerprint == legacyModelCheckFingerprint(provider, model))
    if (!fingerprintMatches) return this
    val verifiedModel = if (check.status == ModelCheckStatus.OK) model.copy(
        chatSupported = true,
        abilities = if (check.toolsVerified) (model.abilities + ModelAbility.TOOL).distinct() else model.abilities,
    ) else model
    val updatedProvider = provider.editModel(verifiedModel)
    val checkedFingerprint = modelCheckFingerprint(credential.provider, verifiedModel)
    val recorded = check.copy(fingerprint = checkedFingerprint, credentialId = credential.credentialId)
    val previousCatalog = catalogState(provider)
    val catalogs = if (check.httpStatus in setOf(401, 402)) {
        freeRouter.catalogs.filterNot { it.providerId == provider.id } + ProviderCatalogState(provider.id,
            providerCatalogFingerprint(provider), check.checkedAt, checkedAt = previousCatalog?.checkedAt ?: 0,
            status = if (check.httpStatus == 401) ModelCheckStatus.AUTH_ERROR else ModelCheckStatus.QUOTA,
            httpStatus = check.httpStatus, missingModelIds = previousCatalog?.missingModelIds.orEmpty(), modelCount = previousCatalog?.modelCount ?: 0)
    } else freeRouter.catalogs.map { catalog ->
        if (catalog.providerId == provider.id && check.status == ModelCheckStatus.OK && catalog.httpStatus in setOf(401, 402))
            catalog.copy(status = ModelCheckStatus.OK, httpStatus = null, attemptedAt = check.checkedAt)
        else catalog
    }
    return copy(
        providers = providers.map { if (it.id == provider.id) updatedProvider else it },
        freeRouter = freeRouter.copy(
            modelChecks = freeRouter.modelChecks.filterNot {
                it.providerId == provider.id && it.modelId == model.id && it.credentialId == credential.credentialId
            } + recorded,
            catalogs = catalogs,
            routeHealth = freeRouter.routeHealth.map { health ->
                if (health.providerId == provider.id && health.modelId == model.id &&
                    health.credentialId == credential.credentialId && check.status == ModelCheckStatus.OK
                ) {
                    health.copy(fingerprint = checkedFingerprint, cooldownUntil = 0, consecutiveFailures = 0, lastHttpStatus = null)
                } else health
            },
            approvedModelIds = freeRouter.approvedModelIds,
        ),
    )
}
