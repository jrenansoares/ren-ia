package br.com.projetoia.app.data.ai

import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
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
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderHttpException
import me.rerere.ai.provider.ProviderResponseMetadata
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.RateLimitInfo
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.supportsConversation
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlinx.serialization.json.Json
import br.com.projetoia.app.data.datastore.Settings
import kotlin.uuid.Uuid

internal const val CHAT_PROBE_TIMEOUT_MS = 12_000L
internal const val CHAT_PROBE_MAX_TOKENS = 16
internal const val CHAT_PROBE_PROMPT = "Reply with OK."
internal const val PROBE_OBSERVATION_WEIGHT = 0.5
/** Tool capability validations (BASIC / AGENT) expire after 30 days. */
internal const val TOOL_VERIFICATION_TTL_MS = 30L * 24L * 60L * 60L * 1_000L

private val probeJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

/**
 * Verified tool-calling capability level for a route:
 * - [NONE]: no verified tool capability (or verification expired/invalidated).
 * - [BASIC]: passed structured tool-call schema probe (legacy `toolsVerified` migrates to at most BASIC).
 * - [AGENT]: passed both BASIC schema probe and multi-turn continuation after `tool_result`.
 * Only [AGENT] routes may enter automatic Programming/OpenCode.
 */
@Serializable
enum class ToolCapabilityLevel {
    NONE,
    BASIC,
    AGENT,
}

@Serializable
enum class ModelCheckStatus {
    OK,
    INCONCLUSIVE,
    TIMEOUT,
    AUTH_ERROR,
    QUOTA,
    UNAVAILABLE,
    NETWORK,
    EMPTY,
    INVALID_REPLY,
    CONFIGURATION,
    ERROR,
    BLOCKED_AUTH,
    BLOCKED_QUOTA,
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
    /** Meaningful output TTFT measured on the streaming chat probe (excludes metadata & reasoning). */
    val meaningfulTtftMs: Long? = null,
    /** First reasoning token time measured on the streaming chat probe, kept separate from TTFT. */
    val reasoningTtftMs: Long? = null,
    /** Actual model name reported by response headers or stream finish, when exposed. */
    val actualModel: String? = null,
    /** Structured Retry-After delay from HTTP error headers, if present. */
    val retryAfterMs: Long? = null,
    /** Structured numeric rate-limit counters parsed from known headers; never raw headers or bodies. */
    val rateLimit: RateLimitInfo? = null,
    /** Verified tool capability level. Null in legacy records (migrates to at most BASIC, never AGENT). */
    val toolLevel: ToolCapabilityLevel? = null,
    /** Epoch ms when [toolLevel] was verified (falls back to [checkedAt] in legacy records). */
    val toolVerifiedAt: Long = 0L,
    /** Outcome of the AGENT continuation stage (tool_result -> final response). */
    val agentToolStatus: ModelCheckStatus? = null,
    val agentToolHttpStatus: Int? = null,
    val agentToolFailureType: String? = null,
    /** Structured Retry-After from a failed BASIC tool stage, if present. */
    val toolRetryAfterMs: Long? = null,
    /** Structured Retry-After from a failed AGENT continuation stage, if present. */
    val agentRetryAfterMs: Long? = null,
    /**
     * Last reasoning-only inconclusive recheck that was merged into this OK
     * record instead of replacing it. Freshness for re-probe purposes counts
     * from here too, so an inconclusive result never forces a paid re-probe.
     */
    val lastInconclusiveAt: Long = 0L,
) {
    fun rawToolLevel(): ToolCapabilityLevel =
        toolLevel ?: if (toolsVerified) ToolCapabilityLevel.BASIC else ToolCapabilityLevel.NONE

    fun isToolVerificationExpired(now: Long = System.currentTimeMillis()): Boolean {
        val raw = rawToolLevel()
        if (raw == ToolCapabilityLevel.NONE) return false
        val verifiedAt = toolVerifiedAt.takeIf { it > 0L } ?: checkedAt
        if (verifiedAt <= 0L) return true
        return now - verifiedAt > TOOL_VERIFICATION_TTL_MS
    }

    fun effectiveToolLevel(now: Long = System.currentTimeMillis()): ToolCapabilityLevel =
        if (isToolVerificationExpired(now)) ToolCapabilityLevel.NONE else rawToolLevel()
}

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
    identityMemo(provider, "check:${model.id}:${modelRouteMaterial(model)}") {
        routeFingerprint(provider, model)
    }

/** Pre-Fase-0 fingerprint, only to recognize legacy records during migration. */
internal fun legacyModelCheckFingerprint(provider: ProviderSetting, model: Model): String =
    // The legacy material serializes the whole model, so the memo key
    // carries the whole model too — same UUID, changed fields, new key.
    identityMemo(provider, "legacy-check:${model.id}:$model") {
        MessageDigest.getInstance("SHA-256").digest(
            probeJson.encodeToString<ProviderSetting>(provider.copyProvider(models = listOf(model))).toByteArray(),
        ).joinToString("") { "%02x".format(it) }
    }

// Per-model lookups run on the main thread during composition. Scanning
// every check/health/quota/telemetry record (and recomputing fingerprints)
// for every model is quadratic and ANR'd Chaves on a real upgrade. Index
// once per records-list instance; identity map because Settings equals/hash
// over thousands of models is itself the quadratic cost. LRU-bounded by
// owner: only the latest few settings snapshots matter, and evicting the
// least recently used one must not wipe the indexes still in use.
// The kind is part of the cache key: owners are records-list instances and
// emptyList() is a shared singleton, so checks/health/quota/telemetry with
// empty lists would otherwise collide on the same owner and serve each
// other's index.
private val routeRecordIndexCache =
    BoundedIdentityCache<Any, HashMap<String, Map<Any, List<Any>>>>(8)

internal fun <T, K : Any> routeRecordIndexBy(
    owner: Any,
    kind: String,
    records: List<T>,
    key: (T) -> K,
): Map<K, List<T>> {
    routeRecordIndexCache.get(owner)?.let { byKind ->
        synchronized(byKind) {
            @Suppress("UNCHECKED_CAST")
            byKind[kind]?.let { return it as Map<K, List<T>> }
        }
    }
    val index = records.groupBy(key)
    val byKind = routeRecordIndexCache.get(owner) ?: HashMap<String, Map<Any, List<Any>>>().also {
        routeRecordIndexCache.put(owner, it)
    }
    synchronized(byKind) {
        @Suppress("UNCHECKED_CAST")
        byKind[kind] = index as Map<Any, List<Any>>
    }
    return index
}

internal fun <T> routeRecordIndex(
    owner: Any,
    kind: String,
    records: List<T>,
    providerId: (T) -> kotlin.uuid.Uuid,
    modelId: (T) -> kotlin.uuid.Uuid,
): Map<Pair<kotlin.uuid.Uuid, kotlin.uuid.Uuid>, List<T>> =
    routeRecordIndexBy(owner, kind, records) { providerId(it) to modelId(it) }

internal fun Settings.modelCheck(provider: ProviderSetting, model: Model): ModelCheck? {
    // Single-credential copies match exactly; a full multi-key provider
    // matches any of its credentials (provider-level UI), never just the first.
    val credentials = provider.resolvedCredentials()
    val candidates = routeRecordIndex(
        freeRouter.modelChecks, "checks", freeRouter.modelChecks, { it.providerId }, { it.modelId },
    )[provider.id to model.id].orEmpty()
    val fingerprintByCredential = HashMap<String, String>()
    var legacyFingerprint: String? = null
    return candidates.lastOrNull { check ->
        when {
            check.credentialId.isNotEmpty() ->
                credentials.any { credential ->
                    credential.credentialId == check.credentialId &&
                        check.fingerprint == fingerprintByCredential.getOrPut(credential.credentialId) {
                            modelCheckFingerprint(credential.provider, model)
                        }
                }
            // Legacy checks were made with an unknown key from the field, so
            // they only carry over when there is exactly one credential.
            else -> credentials.size == 1 &&
                check.fingerprint == (legacyFingerprint
                    ?: legacyModelCheckFingerprint(provider, model).also { legacyFingerprint = it })
        }
    }
}

internal fun Settings.hasPassedModelCheck(provider: ProviderSetting, model: Model): Boolean =
    modelCheck(provider, model)?.status == ModelCheckStatus.OK

/**
 * Whether this OK check is fresh enough to skip a re-probe. A reasoning-only
 * inconclusive recheck merged into the record also counts: inconclusive is
 * no evidence against the route and must not force another paid probe.
 */
internal fun ModelCheck.hasFreshOkCheck(now: Long): Boolean =
    status == ModelCheckStatus.OK && (
        now - checkedAt in 0L until CHECK_VALIDITY_MS ||
            (lastInconclusiveAt > 0L && now - lastInconclusiveAt in 0L until CHECK_VALIDITY_MS)
        )

/**
 * Effective verified tool level for [provider] + [model] at [now].
 * Returns [ToolCapabilityLevel.NONE] if check is missing/failed, expired (> 30 days),
 * or invalidated by a relevant change (fingerprint mismatch or observed actualModel drift).
 */
internal fun Settings.effectiveToolLevel(
    provider: ProviderSetting,
    model: Model,
    now: Long = System.currentTimeMillis(),
): ToolCapabilityLevel {
    val check = modelCheck(provider, model) ?: return ToolCapabilityLevel.NONE
    if (check.status != ModelCheckStatus.OK) return ToolCapabilityLevel.NONE
    val observedActual = routeHealth(provider, model)?.lastActualModel
    if (!check.actualModel.isNullOrBlank() && !observedActual.isNullOrBlank() &&
        !check.actualModel.equals(observedActual, ignoreCase = true)
    ) {
        return ToolCapabilityLevel.NONE
    }
    return check.effectiveToolLevel(now)
}

internal fun Settings.hasAgentToolVerification(
    provider: ProviderSetting,
    model: Model,
    now: Long = System.currentTimeMillis(),
): Boolean = effectiveToolLevel(provider, model, now) == ToolCapabilityLevel.AGENT

/**
 * Keyless anonymous starter lanes, pre-released for chat: exact official
 * endpoint + allowlisted free model ids only. Verified 27/12/2026 against
 * public docs: Pollinations, Kilo gateway (:free / kilo-auto/free), OVH
 * AI Endpoints (2 req/min/IP/model anonymous), AI Horde (anonymous
 * sentinel key, lowest queue priority). Anything else on these hosts is
 * not confirmed free and stays blocked/trust-gated.
 */
internal fun isKeylessAnonymousProvider(provider: ProviderSetting): Boolean {
    val api = provider as? ProviderSetting.OpenAI ?: return false
    val url = runCatching { URI(api.baseUrl) }.getOrNull() ?: return false
    // A real key on a keyless host is an authenticated account: never treat
    // it as anonymous-free (it could be billed), and trust rules apply.
    if (api.apiKey.isNotBlank() && api.apiKey != "0000000000") return false
    if (url.scheme != "https" || url.port !in listOf(-1, 443) || url.userInfo != null ||
        url.rawQuery != null || url.rawFragment != null || api.useResponseApi ||
        api.chatCompletionsPath != "/chat/completions" || api.customHeaders.isNotEmpty()
    ) return false
    val path = url.path.trimEnd('/')
    return when (url.host) {
        "text.pollinations.ai" -> path == "/openai/v1"
        "api.kilo.ai" -> path in setOf("/api/gateway", "/api/gateway/v1")
        "oai.endpoints.kepler.ai.cloud.ovh.net" -> path == "/v1"
        "oai.aihorde.net" -> path == "/v1"
        else -> false
    }
}

internal fun isKeylessStarterModel(provider: ProviderSetting, model: Model): Boolean {
    if (!isKeylessAnonymousProvider(provider)) return false
    val api = provider as ProviderSetting.OpenAI
    val host = runCatching { URI(api.baseUrl).host }.getOrNull()
    return when (host) {
        "text.pollinations.ai" -> model.modelId in setOf("openai-fast", "openai")
        "api.kilo.ai" -> model.modelId == "kilo-auto/free" || model.modelId.endsWith(":free")
        "oai.endpoints.kepler.ai.cloud.ovh.net" -> model.modelId in setOf(
            "gpt-oss-120b", "gpt-oss-20b", "Qwen3.8-27B", "Qwen3.6-27B",
            "qwen3.6-35b-a3b", "Qwen3.5-9B", "DeepSeek-V4.1-Flash-1017",
        )
        // Horde catalog is worker-driven; only the seed model is a starter,
        // a catalog refresh must not flood the pool with unvetted routes.
        "oai.aihorde.net" -> api.apiKey == "0000000000" &&
            model.modelId == "koboldcpp/Meta-Llama-3.1-8B-Instruct"
        else -> false
    }
}

/**
 * The user's one keyless switch, for every automatic lane: pool, starter
 * fallback, manual fallback inside Automatic, auxiliary tasks, and probes.
 * Off — or the first-use notice still undismissed on a clean install —
 * means no anonymous provider is contacted automatically; an explicit
 * pin/manual selection is the caller's separate decision and never goes
 * through here.
 */
internal fun Settings.keylessStartersAllowed(provider: ProviderSetting?): Boolean =
    provider == null || !isKeylessAnonymousProvider(provider) ||
        (freeRouter.keylessStartersEnabled && freeRouter.keylessNoticeDismissed != false)

/** Clean install that has not dismissed the first-use keyless notice yet. */
internal fun Settings.keylessNoticePending(): Boolean =
    freeRouter.keylessStartersEnabled && freeRouter.keylessNoticeDismissed == false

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
            is ProviderSetting.ApiKey -> provider.apiKey.isNotBlank() || isKeylessAnonymousProvider(provider)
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
        isKeylessStarterModel(provider, model)

internal fun modelCheckFailure(error: Throwable): ModelCheckStatus = when (routingFailureCode(error)) {
    400, 422 -> ModelCheckStatus.CONFIGURATION
    401, 403 -> ModelCheckStatus.AUTH_ERROR
    402, 429 -> ModelCheckStatus.QUOTA
    404 -> ModelCheckStatus.UNAVAILABLE
    408, 504 -> ModelCheckStatus.TIMEOUT
    500, 502, 503 -> ModelCheckStatus.UNAVAILABLE
    else -> if (error is java.net.SocketTimeoutException) ModelCheckStatus.TIMEOUT else if (error is IOException) ModelCheckStatus.NETWORK else ModelCheckStatus.ERROR
}

/** Auth/quota failure from a tool stage, which must never read as success. */
internal data class ToolStageAuthQuotaFailure(
    val httpStatus: Int?,
    val retryAfterMs: Long?,
    val failureClass: FailureClass,
)

/**
 * 401/403/402/429 on the BASIC or AGENT tool stage. The chat stage may have
 * passed (check status stays OK for chat eligibility), but the credential
 * signal is real: it must persist a per-credential cooldown and must never
 * clear an existing one.
 */
internal fun ModelCheck.toolAuthOrQuotaFailure(): ToolStageAuthQuotaFailure? {
    val stages = listOf(
        Triple(toolStatus, toolHttpStatus, toolRetryAfterMs),
        Triple(agentToolStatus, agentToolHttpStatus, agentRetryAfterMs),
    )
    for ((stageStatus, stageHttpStatus, stageRetryAfterMs) in stages) {
        val failureClass = when {
            stageHttpStatus == 401 || stageHttpStatus == 403 ||
                stageStatus == ModelCheckStatus.AUTH_ERROR -> FailureClass.AUTH
            stageHttpStatus == 402 -> FailureClass.BILLING_OR_CREDITS
            stageHttpStatus == 429 || stageStatus == ModelCheckStatus.QUOTA ->
                FailureClass.RATE_LIMIT
            else -> null
        }
        if (failureClass != null) {
            return ToolStageAuthQuotaFailure(stageHttpStatus, stageRetryAfterMs, failureClass)
        }
    }
    return null
}

/**
 * Converts a [ModelCheck] into a passive [RouteObservation].
 * Inconclusive (reasoning-only), blocked, or configuration checks return null so they NEVER punish health.
 * A tool-stage 401/429 converts to a failure observation even when the chat
 * stage passed, so the cooldown persists per credential across restarts.
 */
internal fun probeObservationOrNull(check: ModelCheck): RouteObservation? {
    check.toolAuthOrQuotaFailure()?.let { toolFailure ->
        return RouteObservation(
            succeeded = false,
            durationMs = check.durationMs.coerceAtLeast(1L),
            httpStatus = toolFailure.httpStatus,
            retryAfterMs = toolFailure.retryAfterMs ?: check.rateLimit?.retryAfterMs,
            responseMetadata = if (toolFailure.httpStatus != null || check.rateLimit != null) {
                ProviderResponseMetadata(
                    httpStatus = toolFailure.httpStatus,
                    actualModel = check.actualModel,
                    rateLimit = check.rateLimit,
                )
            } else {
                null
            },
            actualModel = check.actualModel,
            failureClass = toolFailure.failureClass,
            mode = TelemetryMode.CHAT,
            inputBucket = InputSizeBucket.SHORT,
            reasoningTtftMs = check.reasoningTtftMs,
            totalLatencyMs = check.durationMs.takeIf { it > 0L },
            observationWeight = PROBE_OBSERVATION_WEIGHT,
        )
    }
    if (check.status in setOf(
            ModelCheckStatus.INCONCLUSIVE,
            ModelCheckStatus.BLOCKED_AUTH,
            ModelCheckStatus.BLOCKED_QUOTA,
            ModelCheckStatus.CONFIGURATION,
        )
    ) {
        return null
    }
    val succeeded = check.status == ModelCheckStatus.OK
    val failureClass = if (succeeded) null else when (check.status) {
        ModelCheckStatus.AUTH_ERROR -> FailureClass.AUTH
        ModelCheckStatus.QUOTA -> if (check.httpStatus == 402) FailureClass.BILLING_OR_CREDITS else FailureClass.RATE_LIMIT
        ModelCheckStatus.TIMEOUT -> FailureClass.TIMEOUT
        ModelCheckStatus.NETWORK -> FailureClass.NETWORK
        ModelCheckStatus.EMPTY -> FailureClass.EMPTY_OUTPUT
        ModelCheckStatus.UNAVAILABLE -> if (check.httpStatus == 404) FailureClass.NOT_FOUND_OR_DEPRECATED else FailureClass.SERVER_ERROR
        ModelCheckStatus.INVALID_REPLY -> FailureClass.UNKNOWN
        ModelCheckStatus.ERROR -> FailureClass.UNKNOWN
        else -> null
    }
    val responseMeta = if (check.httpStatus != null || check.rateLimit != null || check.actualModel != null) {
        ProviderResponseMetadata(
            httpStatus = check.httpStatus,
            actualModel = check.actualModel,
            rateLimit = check.rateLimit,
        )
    } else null
    return RouteObservation(
        succeeded = succeeded,
        durationMs = check.durationMs.coerceAtLeast(1L),
        httpStatus = check.httpStatus,
        retryAfterMs = check.retryAfterMs ?: check.rateLimit?.retryAfterMs,
        responseMetadata = responseMeta,
        actualModel = check.actualModel,
        failureClass = failureClass,
        mode = TelemetryMode.CHAT,
        inputBucket = InputSizeBucket.SHORT,
        meaningfulTtftMs = if (succeeded) check.meaningfulTtftMs else null,
        reasoningTtftMs = check.reasoningTtftMs,
        totalLatencyMs = check.durationMs.takeIf { it > 0L },
        observationWeight = PROBE_OBSERVATION_WEIGHT,
        emptyOutput = check.status == ModelCheckStatus.EMPTY,
    )
}

/**
 * Economical streaming chat probe:
 * - 1 streaming call, short prompt, maxTokens = 16, timeout = 12s, stops immediately on first meaningful text token;
 * - reasoning without text is [ModelCheckStatus.INCONCLUSIVE] and never punishes route health;
 * - tool probe runs ONLY for Programming candidates (and only after chat probe passes).
 */
/** Each stage is one real HTTP call and must be budgeted as such. */
internal enum class ProbeCallStage {
    CHAT,
    TOOL_BASIC,
    TOOL_AGENT,
}

internal class ModelProbe(
    private val resolve: (ProviderSetting) -> Provider<ProviderSetting>,
    private val timeoutMs: Long = CHAT_PROBE_TIMEOUT_MS,
    private val now: () -> Long = System::currentTimeMillis,
    private val clockNanos: () -> Long = System::nanoTime,
    private val nonce: () -> String = { Uuid.random().toString() },
) {
    private fun elapsedMsSince(startNanos: Long): Long =
        ((clockNanos() - startNanos) / 1_000_000L).coerceAtLeast(1L)

    /**
     * [beforeCall] is invoked immediately before EVERY real HTTP call
     * (chat stream, BASIC tool call, AGENT continuation). Returning false
     * means the call must not happen: a denied chat stage yields an
     * inconclusive placeholder the scheduler discards, a denied tool stage
     * keeps the chat result with `toolStatus == null` (not attempted).
     * The scheduler uses it to persist the budget spend before the call,
     * so process death mid-call cannot erase the count.
     */
    suspend fun check(
        provider: ProviderSetting,
        model: Model,
        includeToolProbe: Boolean = isProgrammingRouteAllowed(provider, model),
        includeAgentToolProbe: Boolean = includeToolProbe,
        beforeCall: suspend (ProbeCallStage) -> Boolean = { true },
    ): ModelCheck {
        val startedNanos = clockNanos()
        fun sanitizeFailureType(value: String?): String? =
            value?.takeIf { it.length in 1..80 && it.all { ch -> ch.isLetterOrDigit() || ch == '_' || ch == '$' } }

        fun result(
            status: ModelCheckStatus,
            durationMs: Long = elapsedMsSince(startedNanos),
            tools: Boolean = false,
            httpStatus: Int? = null,
            failureType: String? = null,
            toolStatus: ModelCheckStatus? = null,
            toolHttpStatus: Int? = null,
            toolFailureType: String? = null,
            meaningfulTtftMs: Long? = null,
            reasoningTtftMs: Long? = null,
            actualModel: String? = null,
            retryAfterMs: Long? = null,
            rateLimit: RateLimitInfo? = null,
            toolLevel: ToolCapabilityLevel = if (tools) ToolCapabilityLevel.BASIC else ToolCapabilityLevel.NONE,
            toolVerifiedAt: Long = if (toolLevel != ToolCapabilityLevel.NONE) now() else 0L,
            agentToolStatus: ModelCheckStatus? = null,
            agentToolHttpStatus: Int? = null,
            agentToolFailureType: String? = null,
            toolRetryAfterMs: Long? = null,
            agentRetryAfterMs: Long? = null,
        ) = ModelCheck(
            providerId = provider.id,
            modelId = model.id,
            fingerprint = modelCheckFingerprint(provider, model),
            checkedAt = now(),
            durationMs = durationMs,
            status = status,
            toolsVerified = tools,
            httpStatus = httpStatus,
            failureType = sanitizeFailureType(failureType),
            toolStatus = toolStatus,
            toolHttpStatus = toolHttpStatus,
            toolFailureType = sanitizeFailureType(toolFailureType),
            credentialId = provider.resolvedCredentials().firstOrNull()?.credentialId.orEmpty(),
            meaningfulTtftMs = meaningfulTtftMs,
            reasoningTtftMs = reasoningTtftMs,
            actualModel = sanitizeObservedModel(actualModel),
            retryAfterMs = retryAfterMs,
            rateLimit = rateLimit,
            toolLevel = toolLevel,
            toolVerifiedAt = toolVerifiedAt,
            agentToolStatus = agentToolStatus,
            agentToolHttpStatus = agentToolHttpStatus,
            agentToolFailureType = sanitizeFailureType(agentToolFailureType),
            toolRetryAfterMs = toolRetryAfterMs,
            agentRetryAfterMs = agentRetryAfterMs,
        )

        // A gate failure (e.g. persisting the budget reservation) is not
        // provider evidence: capture it as a denial instead of letting it
        // abort the check/drain. Chat stage -> inconclusive placeholder the
        // scheduler discards; tool stage -> not attempted, chat result
        // stands. Cancellation still propagates.
        suspend fun gateAllows(stage: ProbeCallStage): Boolean = try {
            beforeCall(stage)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }

        if (!canProbeModel(provider, model)) return result(ModelCheckStatus.CONFIGURATION, durationMs = 0L)
        if (!gateAllows(ProbeCallStage.CHAT)) return result(ModelCheckStatus.INCONCLUSIVE, durationMs = 0L)

        var responseMeta: ProviderResponseMetadata? = null
        var actualModel: String? = null
        var meaningfulTtftMs: Long? = null
        var reasoningTtftMs: Long? = null
        var sawReasoning = false
        var sawUnexpectedTool = false

        return try {
            val providerClient = resolve(provider)
            val streamOutcome = withTimeoutOrNull(timeoutMs) {
                providerClient.streamText(
                    provider,
                    listOf(UIMessage.user(CHAT_PROBE_PROMPT)),
                    TextGenerationParams(
                        model = model,
                        maxTokens = CHAT_PROBE_MAX_TOKENS,
                        tools = emptyList(),
                        reasoningLevel = ReasoningLevel.OFF,
                        customHeaders = model.customHeaders,
                        customBody = emptyList(),
                    ),
                ).firstOrNull { chunk ->
                    when (chunk) {
                        is StreamChunk.ResponseMetadata -> {
                            responseMeta = chunk.metadata
                            actualModel = sanitizeObservedModel(chunk.metadata.actualModel) ?: actualModel
                            false
                        }
                        is StreamChunk.Finish -> {
                            actualModel = sanitizeObservedModel(chunk.model) ?: actualModel
                            false
                        }
                        is StreamChunk.ReasoningDelta -> {
                            if (chunk.isReasoningContentChunk()) {
                                sawReasoning = true
                                if (reasoningTtftMs == null) reasoningTtftMs = elapsedMsSince(startedNanos)
                            }
                            false
                        }
                        is StreamChunk.TextDelta -> {
                            if (chunk.isMeaningfulOutputChunk()) {
                                meaningfulTtftMs = elapsedMsSince(startedNanos)
                                true
                            } else {
                                false
                            }
                        }
                        is StreamChunk.ToolCallStart, is StreamChunk.ToolCallDelta -> {
                            sawUnexpectedTool = true
                            false
                        }
                        else -> false
                    }
                }
                true
            }

            val chatTtftMs = meaningfulTtftMs
            if (chatTtftMs == null) {
                val mergedMeta = responseMeta.mergedWithActualModel(actualModel)
                val status = when {
                    // Reasoning without meaningful text (on stream close or timeout) is inconclusive
                    // and never punishes health.
                    sawReasoning -> ModelCheckStatus.INCONCLUSIVE
                    streamOutcome == null -> ModelCheckStatus.TIMEOUT
                    sawUnexpectedTool -> ModelCheckStatus.INVALID_REPLY
                    else -> ModelCheckStatus.EMPTY
                }
                return result(
                    status = status,
                    httpStatus = mergedMeta?.httpStatus?.takeIf { it >= 400 },
                    reasoningTtftMs = reasoningTtftMs,
                    actualModel = mergedMeta?.actualModel,
                    rateLimit = mergedMeta?.rateLimit,
                )
            }

            val mergedMeta = responseMeta.mergedWithActualModel(actualModel)

            // Tool probes run ONLY for Programming candidates.
            if (!includeToolProbe) {
                return result(
                    status = ModelCheckStatus.OK,
                    durationMs = chatTtftMs,
                    tools = false,
                    toolLevel = ToolCapabilityLevel.NONE,
                    meaningfulTtftMs = chatTtftMs,
                    reasoningTtftMs = reasoningTtftMs,
                    actualModel = mergedMeta?.actualModel,
                    rateLimit = mergedMeta?.rateLimit,
                )
            }

            val token = nonce()
            val a = 17 + (token.hashCode().toLong().let { if (it < 0) -it else it } % 70).toInt()
            val b = 29
            val probeTool = Tool(
                name = "connection_probe",
                description = "A harmless structured connection check with nested options and tags. Nothing will be executed.",
                parameters = {
                    InputSchema.Obj(
                        buildJsonObject {
                            putJsonObject("token") { put("type", "string") }
                            putJsonObject("sum") { put("type", "integer") }
                            putJsonObject("options") {
                                put("type", "object")
                                putJsonObject("properties") {
                                    putJsonObject("mode") {
                                        put("type", "string")
                                        put("enum", buildJsonArray {
                                            add(JsonPrimitive("verify"))
                                            add(JsonPrimitive("dry_run"))
                                        })
                                    }
                                    putJsonObject("strict") { put("type", "boolean") }
                                }
                                put("required", buildJsonArray {
                                    add(JsonPrimitive("mode"))
                                    add(JsonPrimitive("strict"))
                                })
                            }
                            putJsonObject("tags") {
                                put("type", "array")
                                putJsonObject("items") { put("type", "string") }
                            }
                        },
                        required = listOf("token", "sum", "options", "tags"),
                    )
                },
                execute = { error("Probe tools are never executed") },
            )

            val toolModel = model.copy(abilities = (model.abilities + ModelAbility.TOOL).distinct())
            val openRouterRequireParams = if (isOfficialOpenRouterEndpoint(provider)) listOf(
                CustomBody("provider", buildJsonObject { put("require_parameters", true) }),
            ) else emptyList()

            val basicPrompt = "Call connection_probe exactly once with token '$token', sum equal to $a + $b, " +
                "options {\"mode\":\"verify\",\"strict\":true}, and tags [\"probe\",\"v2\"]. Do not write text."

            if (!gateAllows(ProbeCallStage.TOOL_BASIC)) {
                // Tool stage not attempted (budget/consent/quiet gate):
                // chat eligibility stands, no tool evidence is claimed.
                return result(
                    status = ModelCheckStatus.OK,
                    durationMs = chatTtftMs,
                    tools = false,
                    toolStatus = null,
                    meaningfulTtftMs = chatTtftMs,
                    reasoningTtftMs = reasoningTtftMs,
                    actualModel = mergedMeta?.actualModel,
                    rateLimit = mergedMeta?.rateLimit,
                    toolLevel = ToolCapabilityLevel.NONE,
                    toolVerifiedAt = 0L,
                )
            }

            var toolHttpStatus: Int? = null
            var toolFailureType: String? = null
            var toolRetryAfterMs: Long? = null
            var validBasicToolCall: UIMessagePart.Tool? = null
            val toolStatus = try {
                val toolReply = withTimeoutOrNull(timeoutMs) {
                    providerClient.generateText(
                        provider,
                        listOf(UIMessage.user(basicPrompt)),
                        TextGenerationParams(
                            model = toolModel,
                            maxTokens = 1024,
                            tools = listOf(probeTool),
                            customHeaders = model.customHeaders,
                            customBody = openRouterRequireParams,
                        ),
                    )
                }
                val toolCalls = toolReply?.message?.getTools().orEmpty()
                val singleCall = toolCalls.singleOrNull()
                val validBasic = singleCall != null && singleCall.toolName == probeTool.name &&
                    runCatching {
                        val args = probeJson.parseToJsonElement(singleCall.input).jsonObject
                        val options = args["options"]?.jsonObject
                        val tags = args["tags"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }
                        args["token"]?.jsonPrimitive?.contentOrNull == token &&
                            args["sum"]?.jsonPrimitive?.intOrNull == a + b &&
                            options != null &&
                            options["mode"]?.jsonPrimitive?.contentOrNull == "verify" &&
                            options["strict"]?.jsonPrimitive?.booleanOrNull == true &&
                            tags == listOf("probe", "v2")
                    }.getOrDefault(false)
                if (validBasic) validBasicToolCall = singleCall
                when {
                    toolReply == null -> ModelCheckStatus.TIMEOUT
                    validBasic -> ModelCheckStatus.OK
                    toolCalls.isEmpty() && toolReply.message.toText().isBlank() -> ModelCheckStatus.EMPTY
                    else -> ModelCheckStatus.INVALID_REPLY
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                toolHttpStatus = routingFailureCode(failure)
                toolFailureType = failure.javaClass.simpleName
                toolRetryAfterMs = (failure as? ProviderHttpException)?.retryAfterMs
                    ?: (failure as? ProviderHttpException)?.metadata?.rateLimit?.retryAfterMs
                modelCheckFailure(failure)
            }

            if (toolStatus != ModelCheckStatus.OK || validBasicToolCall == null) {
                // Tool failure NEVER erases chat eligibility (status remains OK).
                return result(
                    status = ModelCheckStatus.OK,
                    durationMs = chatTtftMs,
                    tools = false,
                    toolStatus = toolStatus,
                    toolHttpStatus = toolHttpStatus,
                    toolFailureType = toolFailureType,
                    toolRetryAfterMs = toolRetryAfterMs,
                    meaningfulTtftMs = chatTtftMs,
                    reasoningTtftMs = reasoningTtftMs,
                    actualModel = mergedMeta?.actualModel,
                    rateLimit = mergedMeta?.rateLimit,
                    toolLevel = ToolCapabilityLevel.NONE,
                    toolVerifiedAt = 0L,
                )
            }

            if (!includeAgentToolProbe) {
                return result(
                    status = ModelCheckStatus.OK,
                    durationMs = chatTtftMs,
                    tools = true,
                    toolStatus = ModelCheckStatus.OK,
                    meaningfulTtftMs = chatTtftMs,
                    reasoningTtftMs = reasoningTtftMs,
                    actualModel = mergedMeta?.actualModel,
                    rateLimit = mergedMeta?.rateLimit,
                    toolLevel = ToolCapabilityLevel.BASIC,
                    toolVerifiedAt = now(),
                )
            }

            // Stage 3: AGENT continuation probe after tool_result.
            val receipt = "rcpt-${token.replace(Regex("[^A-Za-z0-9_-]"), "").take(12).ifEmpty { "ok" }}"
            val toolResultMessage = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = validBasicToolCall.toolCallId.ifBlank { "probe-call-1" },
                        toolName = probeTool.name,
                        input = validBasicToolCall.input,
                        output = listOf(UIMessagePart.Text("""{"status":"ok","receipt":"$receipt"}""")),
                    ),
                ),
            )
            val continuationMessages = listOf(
                UIMessage.user(basicPrompt),
                toolResultMessage,
                UIMessage.user("Tool execution finished. Reply with ACK:$receipt and do not call any tool."),
            )
            if (!gateAllows(ProbeCallStage.TOOL_AGENT)) {
                // Continuation not attempted: BASIC evidence stands.
                return result(
                    status = ModelCheckStatus.OK,
                    durationMs = chatTtftMs,
                    tools = true,
                    toolStatus = ModelCheckStatus.OK,
                    meaningfulTtftMs = chatTtftMs,
                    reasoningTtftMs = reasoningTtftMs,
                    actualModel = mergedMeta?.actualModel,
                    rateLimit = mergedMeta?.rateLimit,
                    toolLevel = ToolCapabilityLevel.BASIC,
                    toolVerifiedAt = now(),
                    agentToolStatus = null,
                )
            }

            var agentHttpStatus: Int? = null
            var agentFailureType: String? = null
            var agentRetryAfterMs: Long? = null
            val agentStatus = try {
                val agentReply = withTimeoutOrNull(timeoutMs) {
                    providerClient.generateText(
                        provider,
                        continuationMessages,
                        TextGenerationParams(
                            model = toolModel,
                            maxTokens = 256,
                            tools = listOf(probeTool),
                            customHeaders = model.customHeaders,
                            customBody = openRouterRequireParams,
                        ),
                    )
                }
                val replyText = agentReply?.message?.toText().orEmpty()
                val repeatedTools = agentReply?.message?.getTools().orEmpty()
                when {
                    agentReply == null -> ModelCheckStatus.TIMEOUT
                    repeatedTools.isEmpty() && replyText.contains("ACK:$receipt") -> ModelCheckStatus.OK
                    repeatedTools.isEmpty() && replyText.isBlank() -> ModelCheckStatus.EMPTY
                    else -> ModelCheckStatus.INVALID_REPLY
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                agentHttpStatus = routingFailureCode(failure)
                agentFailureType = failure.javaClass.simpleName
                agentRetryAfterMs = (failure as? ProviderHttpException)?.retryAfterMs
                    ?: (failure as? ProviderHttpException)?.metadata?.rateLimit?.retryAfterMs
                modelCheckFailure(failure)
            }

            // Agent failure keeps chat eligibility (status = OK) and BASIC level, never entering OpenCode automatic.
            val finalToolLevel = if (agentStatus == ModelCheckStatus.OK) {
                ToolCapabilityLevel.AGENT
            } else {
                ToolCapabilityLevel.BASIC
            }

            result(
                status = ModelCheckStatus.OK,
                durationMs = chatTtftMs,
                tools = true,
                toolStatus = ModelCheckStatus.OK,
                meaningfulTtftMs = chatTtftMs,
                reasoningTtftMs = reasoningTtftMs,
                actualModel = mergedMeta?.actualModel,
                rateLimit = mergedMeta?.rateLimit,
                toolLevel = finalToolLevel,
                toolVerifiedAt = now(),
                agentToolStatus = agentStatus,
                agentToolHttpStatus = agentHttpStatus,
                agentToolFailureType = agentFailureType,
                agentRetryAfterMs = agentRetryAfterMs,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val httpError = failure as? ProviderHttpException
            val errorMeta = httpError?.metadata ?: responseMeta
            result(
                status = modelCheckFailure(failure),
                httpStatus = routingFailureCode(failure),
                failureType = failure.javaClass.simpleName,
                reasoningTtftMs = reasoningTtftMs,
                actualModel = errorMeta?.actualModel,
                retryAfterMs = httpError?.retryAfterMs ?: errorMeta?.rateLimit?.retryAfterMs,
                rateLimit = errorMeta?.rateLimit,
                toolLevel = ToolCapabilityLevel.NONE,
                toolVerifiedAt = 0L,
            )
        }
    }
}

/** Record a result only if the original provider credentials and model configuration still match. */
internal fun Settings.recordModelCheck(check: ModelCheck): Settings {
    val provider = providers.firstOrNull { it.id == check.providerId } ?: return this
    val model = provider.models.firstOrNull { it.id == check.modelId } ?: return this
    val allCredentials = provider.resolvedCredentials()
    val credential = allCredentials.firstOrNull {
        check.credentialId.isEmpty() || it.credentialId == check.credentialId
    } ?: return this
    val fingerprintMatches = check.fingerprint == modelCheckFingerprint(credential.provider, model) ||
        (check.credentialId.isEmpty() && allCredentials.size == 1 &&
            check.fingerprint == legacyModelCheckFingerprint(provider, model))
    if (!fingerprintMatches) return this
    // A chat-only recheck (tool stage not attempted: toolStatus == null) is
    // no evidence against a previously verified tool level for the exact
    // same credential/fingerprint, so the earlier verification stands
    // until its own TTL expires instead of being silently erased.
    val previousCheck = freeRouter.modelChecks.lastOrNull {
        it.providerId == provider.id && it.modelId == model.id && it.credentialId == credential.credentialId
    }
    // Reasoning-only inconclusive is no evidence against a previously OK
    // route: keep the OK record (status, tool level, verification times)
    // and only stamp the inconclusive attempt, which also keeps the route
    // fresh for re-probe purposes instead of forcing a paid re-probe.
    if (check.status == ModelCheckStatus.INCONCLUSIVE &&
        previousCheck != null && previousCheck.status == ModelCheckStatus.OK &&
        previousCheck.fingerprint == modelCheckFingerprint(credential.provider, model)
    ) {
        return copy(
            freeRouter = freeRouter.copy(
                modelChecks = freeRouter.modelChecks.map { existing ->
                    if (existing.providerId == provider.id && existing.modelId == model.id &&
                        existing.credentialId == credential.credentialId
                    ) {
                        existing.copy(lastInconclusiveAt = check.checkedAt)
                    } else {
                        existing
                    }
                },
            ),
        )
    }
    val effectiveCheck = if (
        check.status == ModelCheckStatus.OK && check.toolStatus == null &&
        previousCheck != null && previousCheck.status == ModelCheckStatus.OK &&
        previousCheck.rawToolLevel() != ToolCapabilityLevel.NONE &&
        previousCheck.fingerprint == modelCheckFingerprint(credential.provider, model)
    ) {
        // Preserve the whole tool-stage evidence coherently: agent fields
        // without the BASIC stage they followed (toolStatus/toolHttpStatus)
        // made the recorded check internally inconsistent. A stale agent
        // auth/quota failure is dropped instead of preserved: the fresh
        // chat OK supersedes it, and keeping it would brand every later
        // chat-only recheck with a toolAuthOrQuotaFailure that no longer
        // describes the credential. BASIC evidence still stands.
        val staleAgentAuthQuota = previousCheck.agentToolStatus in setOf(
            ModelCheckStatus.AUTH_ERROR,
            ModelCheckStatus.QUOTA,
        ) || previousCheck.agentToolHttpStatus in setOf(401, 402, 403, 429)
        check.copy(
            toolsVerified = previousCheck.toolsVerified,
            toolStatus = previousCheck.toolStatus,
            toolHttpStatus = previousCheck.toolHttpStatus,
            toolFailureType = previousCheck.toolFailureType,
            toolLevel = previousCheck.toolLevel,
            toolVerifiedAt = previousCheck.toolVerifiedAt,
            agentToolStatus = if (staleAgentAuthQuota) null else previousCheck.agentToolStatus,
            agentToolHttpStatus = if (staleAgentAuthQuota) null else previousCheck.agentToolHttpStatus,
            agentToolFailureType = if (staleAgentAuthQuota) null else previousCheck.agentToolFailureType,
            toolRetryAfterMs = previousCheck.toolRetryAfterMs,
            agentRetryAfterMs = if (staleAgentAuthQuota) null else previousCheck.agentRetryAfterMs,
        )
    } else {
        check
    }
    val verifiedModel = if (effectiveCheck.status == ModelCheckStatus.OK) model.copy(
        chatSupported = true,
        abilities = if (effectiveCheck.toolsVerified) (model.abilities + ModelAbility.TOOL).distinct() else model.abilities,
    ) else model
    val updatedProvider = provider.editModel(verifiedModel)
    val checkedFingerprint = modelCheckFingerprint(credential.provider, verifiedModel)
    val recorded = effectiveCheck.copy(fingerprint = checkedFingerprint, credentialId = credential.credentialId)
    val previousCatalog = catalogState(provider)
    val catalogs = if (allCredentials.size == 1 && check.httpStatus in setOf(401, 402)) {
        freeRouter.catalogs.filterNot { it.providerId == provider.id } + ProviderCatalogState(provider.id,
            providerCatalogFingerprint(provider), check.checkedAt, checkedAt = previousCatalog?.checkedAt ?: 0,
            status = if (check.httpStatus == 401) ModelCheckStatus.AUTH_ERROR else ModelCheckStatus.QUOTA,
            httpStatus = check.httpStatus, missingModelIds = previousCatalog?.missingModelIds.orEmpty(), modelCount = previousCatalog?.modelCount ?: 0)
    } else freeRouter.catalogs.map { catalog ->
        // A tool-stage 401/402 must not clear catalog auth state just
        // because the chat stage passed.
        if (catalog.providerId == provider.id && check.status == ModelCheckStatus.OK &&
            check.toolAuthOrQuotaFailure() == null && catalog.httpStatus in setOf(401, 402)
        )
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
                // Chat OK with a tool-stage 401/429 never clears cooldown.
                if (health.providerId == provider.id && health.modelId == model.id &&
                    health.credentialId == credential.credentialId && check.status == ModelCheckStatus.OK &&
                    check.toolAuthOrQuotaFailure() == null
                ) {
                    health.copy(fingerprint = checkedFingerprint, cooldownUntil = 0, consecutiveFailures = 0, lastHttpStatus = null)
                } else health
            },
        ),
    )
}
