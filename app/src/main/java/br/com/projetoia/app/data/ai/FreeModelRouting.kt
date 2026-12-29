package br.com.projetoia.app.data.ai

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderHttpException
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.supportsConversation
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.findModelById
import br.com.projetoia.app.data.datastore.findProvider
import kotlin.uuid.Uuid

/**
 * Watchdog poll interval: pre-commit it must stay responsive (the silence
 * budget is the failover deadline), post-commit the ceiling is generous,
 * so polling every 50ms for a whole generation is pure wakeups — ~1s is
 * plenty and never exceeds the silence limit itself.
 */
internal fun watchdogPollMs(committed: Boolean, silenceLimitMs: Long): Long =
    if (committed) silenceLimitMs.coerceIn(50L, 1_000L)
    else (silenceLimitMs / 10).coerceIn(10L, 50L)

/**
 * Watchdog state shared between the collector and the watchdog coroutine.
 * Progress, commit and the timeout decision are serialised on one lock:
 * with bare atomics there was a narrow window where the watchdog computed
 * silence/limit from a stale snapshot and then cancelled a stream that had
 * just made progress or just committed (pre-commit budget applied to a
 * committed stream). Here the decision and its claim are atomic against
 * progress/commit — whichever side takes the lock first wins, and a
 * claimed timeout is sticky against late progress.
 */
internal class StreamWatchdogState(private val startedNanos: Long) {
    private val lock = Any()
    private var committed = false
    private var timedOut = false
    private var lastProgressNanos = startedNanos

    fun progress(nowNanos: Long) {
        synchronized(lock) {
            if (!timedOut) lastProgressNanos = nowNanos
        }
    }

    fun commit() {
        synchronized(lock) { committed = true }
    }

    fun isCommitted(): Boolean = synchronized(lock) { committed }

    fun isTimedOut(): Boolean = synchronized(lock) { timedOut }

    /**
     * Atomically decide and claim a timeout against the latest
     * progress/commit. Pre-commit the silence budget applies inside an
     * absolute cap (progress renews silence, never the total deadline);
     * post-commit only the generous inactivity ceiling applies.
     */
    fun checkTimeout(
        nowNanos: Long,
        budgetMs: Long,
        postCommitInactivityMs: Long,
        preCommitCapMs: Long,
    ): Boolean = synchronized(lock) {
        if (timedOut) return true
        val silenceMs = (nowNanos - lastProgressNanos) / 1_000_000L
        val limitMs = if (committed) postCommitInactivityMs else budgetMs
        val preCommitElapsedMs = (nowNanos - startedNanos) / 1_000_000L
        if (silenceMs > limitMs || (!committed && preCommitElapsedMs > preCommitCapMs)) {
            timedOut = true
            true
        } else {
            false
        }
    }
}

internal data class FreeRoute(
    /** Provider copy carrying exactly one explicit credential. */
    val provider: ProviderSetting,
    val model: Model,
    /** Live probe can override missing or stale catalog metadata. */
    val toolsVerified: Boolean = false,
    val credentialId: String = "",
    val selectionReason: AutoSelectionReason? = null,
    val predictedTtftP75Ms: Double? = null,
    val toolLevel: ToolCapabilityLevel = ToolCapabilityLevel.NONE,
    /**
     * Whether this route meets the request's quality floor. Chat ranking sets
     * it from the complexity floor; other route builders enforce their own
     * floors before listing a route, so the default is true. Failover
     * diversification must never prefer a below-floor route over an
     * above-floor one just to change provider.
     */
    val meetsQualityFloor: Boolean = true,
    /** Context-evidence tier (see contextEvidenceTier); lower ranks first. */
    val contextTier: Int = 0,
    /**
     * The user's manually selected model, appended after the automatic
     * pool as a visible last attempt when automatic routing exhausts.
     * Still automatic spending: ChatRequestFactory only builds it when
     * confirmed-free or covered by current trust, and eligiblePool
     * applies the same allowed check as every automatic route. Never
     * used in Programming and never for a pinned model (pin never swaps).
     */
    val isManualFallback: Boolean = false,
)

/**
 * Structural candidate check. A readable positive catalog price blocks
 * automatic use everywhere; unknown price still needs scoped consent, which
 * the route builders check with settings.
 */
internal fun isAutomaticRouteCandidate(provider: ProviderSetting, model: Model): Boolean {
    if (!canProbeModel(provider, model)) return false
    val host = (provider as? ProviderSetting.ApiKey)?.let {
        runCatching { java.net.URI(it.baseUrl).host?.lowercase(java.util.Locale.ROOT) }.getOrNull()
    }
    if (host == "openrouter.ai" && !isOfficialOpenRouterEndpoint(provider)) return false
    val pricing = model.pricing ?: return true
    // Any positive component blocks; an unreadable component might be a
    // positive charge in another shape, so it blocks too.
    return pricing.components().all { component ->
        component.toBigDecimalOrNull()?.let { it <= java.math.BigDecimal.ZERO } == true
    }
}

/** Whether [model] on [provider] satisfies the automatic cost policy (confirmed free or provider-trusted). */
internal fun Settings.isCostPolicyAllowed(provider: ProviderSetting, model: Model): Boolean =
    model.id !in freeRouter.excludedModelIds &&
        keylessStartersAllowed(provider) &&
        isAutomaticRouteCandidate(provider, model) &&
        (isConfirmedFreeProbe(provider, model) ||
            provider.resolvedCredentials().any {
                isChatTrustSufficientForModel(provider, it.credentialId, model)
            })

/**
 * Resolves a model for auxiliary/background tasks (titles, suggestions, memory, OCR, translation),
 * enforcing the free-router cost policy whenever [enforceFreePolicy] is true (A16-R04).
 */
internal fun Settings.resolveAuxiliaryRoute(
    preferredModelId: Uuid?,
    enforceFreePolicy: Boolean = freeRouter.enabled,
    requireTools: Boolean = false,
    requireVision: Boolean = false,
    /** Estimated proven minimum window for the auxiliary input, when its size is known. */
    minContextTokens: Int? = null,
    /**
     * Content from a Programming conversation: only a credential with
     * Programming trust may receive it, never a keyless starter and
     * never on chat trust alone — enforced here, not only by callers.
     */
    programmingMode: Boolean = false,
): Pair<ProviderSetting, Model>? {
    fun contextFits(model: Model): Boolean {
        val required = minContextTokens ?: return true
        val ctx = model.contextLength
        if (ctx != null && ctx >= required) return true
        return (ctx == null || model.contextLengthIsPrior) &&
            required <= UNKNOWN_CONTEXT_SMALL_REQUEST_MAX_TOKENS
    }
    val preferredModel = preferredModelId?.let { findModelById(it) }
    val preferredProvider = preferredModel?.findProvider(providers)
    // The keyless switch, the undismissed first-use notice and the user's
    // excluded list bind every auxiliary lane (title, suggestions,
    // translation, memory, OCR), even a manually configured fast model
    // with the free router off: background content never leaks to a
    // starter the user turned off or a model they excluded.
    val preferredAllowed = preferredModel != null && preferredProvider != null &&
        preferredModel.id !in freeRouter.excludedModelIds &&
        keylessStartersAllowed(preferredProvider) &&
        (!programmingMode || !isKeylessAnonymousProvider(preferredProvider))
    if (preferredModel != null && preferredProvider != null && preferredAllowed) {
        if (!enforceFreePolicy && !programmingMode) {
            // Even a manually configured auxiliary model executes through
            // one explicit credential copy, never the multi-key field.
            explicitProviderCopy(preferredProvider, preferredModel)?.let {
                return it to preferredModel
            }
        }
        // Consent and tool verification belong to one exact credential:
        // "some key is consented" must never execute through another key.
        val credential = preferredProvider.resolvedCredentials().firstOrNull { candidate ->
            contextFits(preferredModel) &&
                isCostPolicyAllowed(candidate.provider, preferredModel) &&
                (!programmingMode ||
                    hasProgrammingTrustForCredential(preferredProvider, candidate.credentialId)) &&
                (!requireTools || ModelAbility.TOOL in preferredModel.abilities ||
                    modelCheck(candidate.provider, preferredModel)?.toolsVerified == true) &&
                (!requireVision || Modality.IMAGE in preferredModel.inputModalities)
        }
        if (credential != null) return credential.provider to preferredModel
    }
    val fallback = automaticRoutes(
        task = "",
        preferredModelId = preferredModelId,
        scope = if (programmingMode) ConsentScope.PROGRAMMING else ConsentScope.CHAT,
        minContextTokens = minContextTokens,
    ).firstOrNull { route ->
        (!programmingMode || !isKeylessAnonymousProvider(route.provider)) &&
        (!requireTools || ModelAbility.TOOL in route.model.abilities || route.toolsVerified) &&
            (!requireVision || Modality.IMAGE in route.model.inputModalities)
    } ?: return null
    return fallback.provider to fallback.model
}

/**
 * One explicit credential copy for manual/pinned execution. The executed
 * credential is the one trusted for [scope] (confirmed-free counts as
 * chat-allowed, matching the hard filters; it never substitutes
 * Programming trust), preferring a trusted+verified credential. The
 * multi-key field itself is never handed to a provider client, and the
 * first key in the field is never executed just for being first.
 *
 * When [requireConsent] is true (Programming) and no credential is
 * trusted for code, returns null so the caller fails closed instead of
 * sending code to an untrusted provider. Manual chat selection is the
 * user's explicit choice and may run an untrusted/unknown-cost model
 * (warned at selection time), so chat callers pass false.
 */
internal fun Settings.explicitProviderCopy(
    provider: ProviderSetting,
    model: Model,
    scope: ConsentScope = ConsentScope.CHAT,
    requireConsent: Boolean = false,
): ProviderSetting? {
    val credentials = provider.resolvedCredentials()
    fun eligible(candidate: ResolvedCredential): Boolean = when (scope) {
        ConsentScope.PROGRAMMING ->
            hasProgrammingTrustForCredential(provider, candidate.credentialId)
        ConsentScope.CHAT, ConsentScope.PROBE ->
            isChatTrustSufficientForModel(provider, candidate.credentialId, model) ||
                isConfirmedFreeProbe(candidate.provider, model)
    }
    val consented = credentials.firstOrNull {
        eligible(it) && hasPassedModelCheck(it.provider, model)
    } ?: credentials.firstOrNull { eligible(it) }
    if (consented != null) return consented.provider
    if (requireConsent) return null
    return credentials.firstOrNull()?.provider ?: provider
}

/** User-requested provider order for failover; a selected model always stays first. */
internal fun providerFallbackPriority(provider: ProviderSetting): Int {
    if (provider is ProviderSetting.Google && !provider.vertexAI) return 0
    val host = (provider as? ProviderSetting.ApiKey)?.let {
        runCatching { java.net.URI(it.baseUrl).host?.lowercase(java.util.Locale.ROOT) }.getOrNull()
    }
    return when (host) {
        "api.deepseek.com" -> 1
        "integrate.api.nvidia.com" -> 2
        "api.groq.com" -> 3
        "openrouter.ai" -> 4
        "text.pollinations.ai" -> 6
        else -> 5
    }
}

internal fun routeScore(model: Model, task: String): Int {
    val name = (model.modelId + " " + model.displayName).lowercase(java.util.Locale.ROOT)
    val query = task.lowercase(java.util.Locale.ROOT)
    var score = 0
    if (listOf("código", "codigo", "program", "github", "reposit", "script", "bug").any { it in query }) {
        if (listOf("coder", "code", "coding").any { it in name }) score += 20
        if (ModelAbility.TOOL in model.abilities) score += 10
    }
    if (listOf("planej", "analise", "análise", "racioc", "matem").any { it in query } && ModelAbility.REASONING in model.abilities) score += 10
    return score
}

internal fun Settings.automaticRoutes(
    task: String,
    preferredModelId: Uuid? = null,
    scope: ConsentScope = ConsentScope.CHAT,
    now: Long = System.currentTimeMillis(),
    minContextTokens: Int? = null,
    requireTools: Boolean = false,
    requireVision: Boolean = false,
    messages: List<UIMessage> = emptyList(),
    /** Compression opts out: long history never goes to an unknown window. */
    allowUnknownContextLastResort: Boolean = true,
): List<FreeRoute> {
    if (scope == ConsentScope.CHAT) {
        val mode = if (preferredModelId != null) {
            if (freeRouter.selectionMode == ModelSelectionMode.PINNED) ModelSelectionMode.PINNED else ModelSelectionMode.PREFERRED
        } else {
            ModelSelectionMode.AUTO
        }
        return rankChatRoutes(
            ChatRankingRequest(
                task = task,
                messages = messages,
                preferredModelId = preferredModelId,
                selectionMode = mode,
                isNewConversation = false,
                requireVision = requireVision,
                requireTools = requireTools,
                minContextTokens = minContextTokens,
                now = now,
                explorationRoll = 1.0,
                allowUnknownContextLastResort = allowUnknownContextLastResort,
            ),
        ).routes
    }
    return evaluateAutomaticRoutes(
        RouteHardFilterSpec(
            scope = scope,
            requireVision = requireVision,
            requireTools = requireTools,
            minContextTokens = minContextTokens,
            now = now,
        ),
    ).eligible.sortedWith(
        compareBy<FreeRoute> { it.contextTier }
            .thenBy { if (it.model.id == preferredModelId) 0 else 1 }
            .thenBy { providerFallbackPriority(it.provider) }
            .thenByDescending { routeScore(it.model, task) + routeLearningScore(routeHealth(it.provider, it.model)) }
            .thenBy { it.model.modelId }
            .thenBy { it.credentialId },
    )
}

internal fun routingFailureCode(error: Throwable): Int? =
    (error as? ProviderHttpException)?.statusCode ?: error.cause?.let { routingFailureCode(it) } ?: Regex("(?<![0-9])(400|401|402|403|404|408|413|422|429|500|502|503|504)(?![0-9])")
        .find(error.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()

/**
 * Final message when every failover attempt is spent. A 429 exhaustion
 * says so plainly, with the earliest provider wait when known, instead
 * of a generic unavailability note.
 */
internal fun exhaustedRoutesMessage(
    last: Throwable?,
    earliestRetryAfterMs: Long?,
    failureClasses: List<FailureClass> = emptyList(),
): String {
    // Dominant real reason, not a generic shrug: with a tiny pool the last
    // failure alone hides why every route died.
    val dominant = failureClasses.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
        ?: if (last != null && isRateLimitFailure(last)) FailureClass.RATE_LIMIT else null
    val wait = retryAfterSeconds(earliestRetryAfterMs ?: last?.let { rateLimitException(it)?.retryAfterMs })
    val reason = when (dominant) {
        FailureClass.RATE_LIMIT -> "Todos os modelos disponíveis atingiram o limite de uso (HTTP 429)."
        FailureClass.TIMEOUT -> "Os modelos disponíveis demoraram demais para responder."
        FailureClass.SERVER_ERROR -> "Os provedores disponíveis retornaram erro do servidor."
        FailureClass.NETWORK -> "A conexão com os provedores falhou."
        FailureClass.EMPTY_OUTPUT -> "Os modelos disponíveis responderam vazio."
        FailureClass.AUTH -> "A chave dos provedores disponíveis foi recusada."
        FailureClass.BILLING_OR_CREDITS -> "Os provedores disponíveis estão sem créditos."
        else -> "Nenhum modelo disponível conseguiu responder agora."
    }
    val waitText = when {
        wait != null -> " Aguarde cerca de $wait segundos e tente de novo."
        dominant == FailureClass.RATE_LIMIT -> " Aguarde alguns minutos e tente de novo."
        else -> " Aguarde e tente de novo."
    }
    return "$reason O trabalho foi preservado.$waitText " +
        "O diagnóstico em Roteamento automático de IAs mostra o motivo de cada rota."
}

/** Failures worth one more round after a short wait; auth/billing/config never heal in seconds. */
internal val TRANSIENT_FAILURE_CLASSES = setOf(
    FailureClass.RATE_LIMIT,
    FailureClass.TIMEOUT,
    FailureClass.SERVER_ERROR,
    FailureClass.NETWORK,
    FailureClass.EMPTY_OUTPUT,
)

/** Longest provider-mandated wait the chat will sit through for one retry round. */
internal const val MAX_TRANSIENT_RETRY_WAIT_MS = 10_000L

/**
 * Chat total failover deadline. Generous on purpose: per-attempt silence
 * budgets keep each route honest, but sequential slow free routes must not
 * sum into a dead second message. Fast comes from quick per-attempt
 * failover and conversation affinity, not from a 10s give-up.
 */
internal const val FAILOVER_TOTAL_DEADLINE_MS = 45_000L

/** Chat attempts per request: enough to walk a useful pool, bounded by the deadline. */
internal const val MAX_FAILOVER_ATTEMPTS = 10

/** Programming keeps its own tighter attempt cap; its deadlines are separate. */
internal const val MAX_PROGRAMMING_FAILOVER_ATTEMPTS = 3

/** Spec 15.2 (Programming): per-attempt deadline cap and per-step deadline. */
internal const val PROGRAMMING_ATTEMPT_DEADLINE_MS = 120_000L
internal const val PROGRAMMING_STEP_DEADLINE_MS = 300_000L

/** Default total failover deadline per mode: chat spec 15.1, programming 15.2. */
internal fun defaultFailoverDeadlineMs(mode: TelemetryMode): Long = when (mode) {
    TelemetryMode.CHAT -> FAILOVER_TOTAL_DEADLINE_MS
    TelemetryMode.PROGRAMMING -> PROGRAMMING_STEP_DEADLINE_MS
}

/**
 * Post-commit silence ceiling for generateText: a committed generation that
 * stops producing chunks is hung, not healthy, and must not hold the
 * inference lease until the provider read timeout (10 min). Progress chunks
 * renew it, so a long generation that keeps streaming is never cancelled.
 */
internal const val POST_COMMIT_INACTIVITY_MS = 120_000L

/**
 * Chunk carrying real generation progress: meaningful output (text, tool-call
 * name/arguments, server tool, image) or non-whitespace reasoning. Metadata,
 * usage, framing and whitespace-only deltas are not progress and never renew
 * the inactivity watchdog.
 */
internal fun StreamChunk.isProgressChunk(): Boolean =
    isMeaningfulOutputChunk() || isReasoningContentChunk()

/**
 * Per-attempt pre-commit silence budget.
 *
 * Chat (spec 15.1): the smaller of the remaining total deadline and
 * max(3s, predicted TTFT p75 * 2), capped at 8s and at 80% of the total
 * deadline so one attempt always leaves room to fail over. An unmeasured
 * route uses the ranking cold-start estimate, never 0: a healthy cold
 * leader is not killed by the 3s floor alone.
 *
 * Programming (spec 15.2): based on historical total latency (the route's
 * predicted latency), with a 30s floor — reasoning before the first token
 * is normal in a coding step — and the 120s per-attempt cap, inside the
 * 300s per-step deadline. The chat formula must never apply here: the
 * 2.5s default prediction would cap a coding attempt at ~5s.
 *
 * Floors scale down with a smaller configured total deadline.
 */
internal fun failoverAttemptBudgetMs(
    predictedTtftP75Ms: Double?,
    remainingMs: Long,
    totalDeadlineMs: Long,
    mode: TelemetryMode = TelemetryMode.CHAT,
): Long {
    val (floorMs, attemptCapMs) = when (mode) {
        TelemetryMode.CHAT ->
            minOf(3_000L, (totalDeadlineMs / 3).coerceAtLeast(1L)) to 6_000L
        TelemetryMode.PROGRAMMING ->
            minOf(30_000L, (totalDeadlineMs / 10).coerceAtLeast(1L)) to PROGRAMMING_ATTEMPT_DEADLINE_MS
    }
    val predictedMs = predictedTtftP75Ms ?: COLD_START_GENERAL_TTFT_MS
    val capMs = maxOf(floorMs, (predictedMs * 2).toLong())
        .coerceAtMost(attemptCapMs)
        .coerceAtMost(maxOf(floorMs, totalDeadlineMs * 4 / 5))
    return minOf(remainingMs, capMs).coerceAtLeast(1L)
}

private val failoverToolJson = Json { ignoreUnknownKeys = true; isLenient = false }

internal fun isValidToolCall(
    toolName: String,
    rawInput: String,
    declaredTools: List<Tool>,
): Boolean {
    val cleanName = toolName.trim()
    if (cleanName.isEmpty()) return false
    val trimmedInput = rawInput.trim()
    if (declaredTools.isNotEmpty()) {
        val definition = declaredTools.firstOrNull { it.name == cleanName } ?: return false
        val parsed = runCatching {
            failoverToolJson.parseToJsonElement(trimmedInput.ifEmpty { "{}" })
        }.getOrNull() as? JsonObject ?: return false
        val schema = runCatching { definition.parameters() }.getOrNull() as? InputSchema.Obj
        if (schema != null) {
            val required = schema.required.orEmpty()
            if (required.any { key -> key !in parsed || parsed[key] == JsonNull }) {
                return false
            }
        }
        return true
    }
    if (trimmedInput.isNotEmpty()) {
        return runCatching { failoverToolJson.parseToJsonElement(trimmedInput) }.getOrNull() is JsonObject
    }
    return true
}

internal fun UIMessage.hasInvalidToolCall(declaredTools: List<Tool>): Boolean =
    parts.filterIsInstance<UIMessagePart.Tool>().any { tool ->
        !isValidToolCall(tool.toolName, tool.input, declaredTools)
    }

internal fun defaultAutoRouteStatus(route: FreeRoute, reason: AutoSelectionReason): String {
    val modelName = route.model.displayName.ifBlank { route.model.modelId }
    val shortReason = reason.shortFallbackLabel(route.predictedTtftP75Ms)
    return "Usando ${route.provider.name} · $modelName — $shortReason"
}

private class FailoverInactivityTimeoutException : IOException("Failover inactivity deadline exceeded")
private class InvalidToolCallFailoverException : IOException("Provider returned invalid tool call")

private class StreamToolCallAccumulator(
    val id: String,
    val name: StringBuilder = StringBuilder(),
    val input: StringBuilder = StringBuilder(),
)

/**
 * Re-filter already-ranked chat routes against a grown required context
 * (real tool definitions/system prompts known only after ranking), applying
 * the same tier rule as ranking. Tier-3 last-resort routes stay; catalog
 * too-small routes drop; unknown/prior-only survive only under the
 * small-request floor. Result is tier-ordered, stable within a tier.
 */
internal fun filterChatRoutesForRequiredContext(
    routes: List<FreeRoute>,
    requiredContextTokens: Int,
): List<FreeRoute> = routes.mapNotNull { route ->
    if (route.contextTier >= 3) return@mapNotNull route
    val ctx = route.model.contextLength
    when {
        ctx != null && ctx >= requiredContextTokens ->
            route.copy(contextTier = if (route.model.contextLengthIsPrior) 1 else 0)
        (ctx == null || route.model.contextLengthIsPrior) &&
            requiredContextTokens <= UNKNOWN_CONTEXT_SMALL_REQUEST_MAX_TOKENS ->
            route.copy(contextTier = 2)
        else -> null
    }
}.sortedBy { it.contextTier }

/**
 * Bounded failover before any committed output:
 * - Total failover deadline per mode (chat 10s spec 15.1; programming 300s
 *   per step spec 15.2), bounding when a new attempt may start.
 * - Up to 3 diversified attempts (preferring distinct providers and credentials).
 * - Replaceable attempts buffer pre-commit chunks and never emit partials on failover.
 * - Empty responses and invalid tool calls never count as success.
 * - Committed output is never replayed on another model.
 */
internal class FreeRoutingProvider(
    private val resolve: (ProviderSetting) -> Provider<ProviderSetting>,
    private val candidates: List<FreeRoute>,
    private val status: MutableStateFlow<String?>,
    private val allowed: (ProviderSetting, Model) -> Boolean = ::isAutomaticRouteCandidate,
    private val observe: suspend (FreeRoute, RouteObservation) -> Unit = { _, _ -> },
    private val mode: TelemetryMode = TelemetryMode.CHAT,
    private val clockNanos: () -> Long = System::nanoTime,
    private val inferenceLimiter: InferenceActivityLimiter? = null,
    totalFailoverDeadlineMs: Long? = null,
    maxFailoverAttempts: Int? = null,
    private val postCommitInactivityMs: Long = POST_COMMIT_INACTIVITY_MS,
    private val statusFormatter: (FreeRoute, AutoSelectionReason) -> String = ::defaultAutoRouteStatus,
    /** Proven minimum window for this request; null falls back to params.model.contextLength. */
    private val requiredContextTokens: Int? = null,
    /** Short wait before the single transient-failure retry round (chat only). */
    private val transientRetryDelayMs: Long = 3_000L,
) : Provider<ProviderSetting> {
    /** Effective total deadline: explicit override, else the mode default. */
    private val totalDeadlineMs: Long = totalFailoverDeadlineMs ?: defaultFailoverDeadlineMs(mode)
    private val maxFailoverAttempts: Int = maxFailoverAttempts ?: when (mode) {
        TelemetryMode.CHAT -> MAX_FAILOVER_ATTEMPTS
        TelemetryMode.PROGRAMMING -> MAX_PROGRAMMING_FAILOVER_ATTEMPTS
    }

    var activeModelId: Uuid? = null
        private set
    var activeSelectionReason: AutoSelectionReason? = null
        private set
    private var preferred: FreeRoute? = null
    // Exploration leads only the first step of the turn; later steps return
    // to the ranked leader instead of persisting the explored route.
    private var explorationSpent = false
    private val blockedCredentials = mutableSetOf<String>()
    /** Providers skipped for the rest of this chat request after timeout/5xx/network. */
    private val skippedProviders = mutableSetOf<Uuid>()
    // After a proven context failure, failover never tries a window smaller
    // than the one that failed (unknown/prior cannot prove they are not).
    private var contextFailureFloorTokens = 0

    private val cooldownUntil = ConcurrentHashMap<String, Long>()

    override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = candidates.map { it.model }

    /**
     * Same context rule as ranking, re-checked per step: catalog-known (or
     * prior, chat only) window that fits; unknown/prior-only only for a
     * small chat request or as the tier-3 last resort. Programming always
     * requires catalog proof. Without an explicit requirement the legacy
     * params.model window is the minimum.
     */
    private fun contextFitsRequirement(route: FreeRoute, params: TextGenerationParams): Boolean {
        val required = requiredContextTokens ?: params.model.contextLength ?: return true
        if (route.contextTier >= 3 && mode == TelemetryMode.CHAT) return true
        val ctx = route.model.contextLength
        if (ctx != null && ctx >= required) {
            return mode == TelemetryMode.CHAT || !route.model.contextLengthIsPrior
        }
        val unknownOrPrior = ctx == null || route.model.contextLengthIsPrior
        return mode == TelemetryMode.CHAT && unknownOrPrior &&
            required <= UNKNOWN_CONTEXT_SMALL_REQUEST_MAX_TOKENS
    }

    private fun requiredModalities(messages: List<UIMessage>): Set<Modality> {
        val required = mutableSetOf(Modality.TEXT)
        if (messages.any { msg -> msg.parts.any { it is UIMessagePart.Image } }) {
            required += Modality.IMAGE
        }
        return required
    }

    private fun eligiblePool(params: TextGenerationParams, messages: List<UIMessage>): List<FreeRoute> {
        val now = System.currentTimeMillis()
        val eligible = candidates.filter {
            // allowed binds the manual fallback too: it is automatic
            // spending, so a paid/unreadable price never rides it in.
            allowed(it.provider, it.model) &&
                it.credentialId !in blockedCredentials &&
                (cooldownUntil[cooldownKey(it)] ?: 0) <= now &&
                (params.tools.isEmpty() || ModelAbility.TOOL in it.model.abilities || it.toolsVerified) &&
                // Filter by the modalities this turn actually carries, not
                // the ranked leader's: a vision leader must not evict every
                // text-only route (including the manual fallback) from a
                // text-only conversation.
                it.model.inputModalities.containsAll(requiredModalities(messages)) &&
                contextFitsRequirement(it, params)
        }
        // Continuity never overrides the quality floor: the preferred route
        // (previous step's winner) only leads when it meets the floor, or
        // when no above-floor route exists in this step's pool at all.
        val anyAboveFloor = eligible.any { it.meetsQualityFloor }
        fun leadsAsPreferred(route: FreeRoute): Boolean =
            route.model.id == preferred?.model?.id &&
                route.credentialId == preferred?.credentialId &&
                (route.meetsQualityFloor || !anyAboveFloor)
        return eligible.sortedWith(
            compareBy<FreeRoute> { if (it.isManualFallback) 1 else 0 }
                .thenBy { if (anyAboveFloor && !it.meetsQualityFloor) 1 else 0 }
                .thenBy { it.contextTier }
                .thenBy {
                    if (explorationSpent && it.selectionReason == AutoSelectionReason.EXPLORATION) 1 else 0
                }
                .thenBy { if (leadsAsPreferred(it)) 0 else 1 },
        )
    }

    /** Called once the pool for a step is fixed: exploration never leads a later step. */
    private fun markExplorationSpent() {
        if (candidates.any { it.selectionReason == AutoSelectionReason.EXPLORATION }) {
            explorationSpent = true
        }
    }

    private fun nextDiversifiedCandidate(
        pool: List<FreeRoute>,
        triedKeys: Set<String>,
        triedProviders: Set<Uuid>,
        triedCredentials: Set<String>,
    ): FreeRoute? {
        val remaining = pool.filter { route ->
            cooldownKey(route) !in triedKeys && route.credentialId !in blockedCredentials &&
                (route.isManualFallback || route.provider.id !in skippedProviders) &&
                (contextFailureFloorTokens <= 0 ||
                    (!route.model.contextLengthIsPrior &&
                        (route.model.contextLength ?: 0) >= contextFailureFloorTokens))
        }
        if (remaining.isEmpty()) return null
        // Manual fallback only after the automatic pool is spent: no
        // automatic route left, or the automatic attempt budget is used.
        val automatic = remaining.filter { !it.isManualFallback }
        if (automatic.isEmpty() || triedKeys.size >= maxFailoverAttempts) {
            return remaining.firstOrNull { it.isManualFallback } ?: automatic.firstOrNull()
        }
        if (triedKeys.isEmpty()) return automatic.first()
        // Diversify only among routes above the quality floor: changing
        // provider never justifies skipping an above-floor route for a
        // below-floor one. Below-floor routes are last-resort failover only,
        // once no above-floor route remains (or none ever met the floor).
        val aboveFloor = automatic.filter { it.meetsQualityFloor }
        val pool = if (aboveFloor.isNotEmpty()) aboveFloor else automatic
        // Diversify across providers first, then distinct credentials, then remaining models.
        return pool.firstOrNull { it.provider.id !in triedProviders && it.credentialId !in triedCredentials }
            ?: pool.firstOrNull { it.credentialId !in triedCredentials }
            ?: pool.first()
    }

    private fun cooldownKey(route: FreeRoute) =
        "${route.provider.id}:${route.model.id}:${route.credentialId}"

    private fun failed(route: FreeRoute, error: Throwable): FailureClassification? {
        if (error is CancellationException && error !is TimeoutCancellationException) throw error
        val code = routingFailureCode(error)
        if (isProvenContextFailure(error, code)) {
            contextFailureFloorTokens = maxOf(
                contextFailureFloorTokens,
                route.model.contextLength ?: requiredContextTokens ?: 0,
            )
        }
        val isTimeout = error is TimeoutCancellationException || error is FailoverInactivityTimeoutException
        if (error !is IOException && code == null && !isTimeout) return null
        val classification = classifyRoutingFailure(
            error = error,
            httpStatus = code,
            semanticFailure = when (error) {
                is FailoverInactivityTimeoutException -> FailureClass.TIMEOUT
                is InvalidToolCallFailoverException -> FailureClass.INVALID_TOOL_CALL
                else -> null
            },
        )
        cooldownUntil[cooldownKey(route)] = System.currentTimeMillis() + classification.cooldownMs
        inferenceLimiter?.recordFailureSignal(route.provider.id, route.credentialId, route.model.id, classification)
        // Right-scope skip: a provider that timed out / 5xx / dropped the
        // connection is skipped whole for this chat request instead of
        // burning attempts on its other models; the 90s pause is the
        // classification cooldown. 429 stays route/key-scoped.
        if (mode == TelemetryMode.CHAT && classification.failureClass in setOf(
                FailureClass.TIMEOUT, FailureClass.SERVER_ERROR, FailureClass.NETWORK,
            )
        ) {
            skippedProviders += route.provider.id
        }
        if (classification.cooldownScope == CooldownScope.CREDENTIAL) {
            blockedCredentials += route.credentialId
        }
        return classification
    }

    private suspend fun report(route: FreeRoute, observation: RouteObservation) {
        try { observe(route, observation) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* Statistics cannot fail or replay a completed inference request. */ }
    }

    private fun requestModel(route: FreeRoute): Model = if (route.toolsVerified) {
        route.model.copy(abilities = (route.model.abilities + ModelAbility.TOOL).distinct())
    } else route.model

    private fun select(route: FreeRoute, isFallbackAttempt: Boolean) {
        val reason = if (route.isManualFallback) {
            AutoSelectionReason.MANUAL_FALLBACK
        } else if (route.contextTier >= 3) {
            AutoSelectionReason.UNKNOWN_CONTEXT_LAST_RESORT
        } else if (isFallbackAttempt) {
            AutoSelectionReason.FALLBACK_AFTER_FAILURE
        } else {
            route.selectionReason ?: AutoSelectionReason.BEST_AVAILABLE
        }
        activeModelId = route.model.id
        activeSelectionReason = reason
        preferred = route
        status.value = statusFormatter(route, reason)
    }

    private fun elapsedMsSince(startNanos: Long): Long =
        ((clockNanos() - startNanos) / 1_000_000L).coerceAtLeast(1L)

    private fun remainingDeadlineMs(failoverStartNanos: Long): Long {
        val elapsed = ((clockNanos() - failoverStartNanos) / 1_000_000L).coerceAtLeast(0L)
        return totalDeadlineMs - elapsed
    }

    /**
     * Per-attempt silence budget for [route]; see [failoverAttemptBudgetMs].
     * It is a silence ceiling, not a wall clock: every progress chunk
     * (reasoning or tool-call arguments still streaming) renews it, so a long
     * reasoning phase or a large tool call is never cancelled while it is
     * demonstrably alive; a leader that goes silent still dies inside it.
     */
    private fun attemptBudgetMs(route: FreeRoute, remainingMs: Long): Long =
        failoverAttemptBudgetMs(route.predictedTtftP75Ms, remainingMs, totalDeadlineMs, mode)

    /** Automatic attempts plus one visible manual-fallback attempt, when present. */
    private fun attemptCap(pool: List<FreeRoute>): Int =
        maxFailoverAttempts + if (pool.any { it.isManualFallback }) 1 else 0

    private fun manualFallbackPending(pool: List<FreeRoute>, triedKeys: Set<String>): Boolean =
        pool.any { it.isManualFallback && cooldownKey(it) !in triedKeys }

    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
        val lease = inferenceLimiter?.beginRealInference()
        return try {
            var last: Throwable? = null
            var earliestRetryAfterMs: Long? = null
            val bucket = inputSizeBucketForMessages(messages, params.tools.size)
            var failoverStartNanos = clockNanos()
            val pool = eligiblePool(params, messages)
            markExplorationSpent()
            val triedKeys = mutableSetOf<String>()
            val triedProviders = mutableSetOf<Uuid>()
            val triedCredentials = mutableSetOf<String>()
            var attempts = 0
            val failureClasses = mutableListOf<FailureClass>()
            val routeMandateUntilMs = mutableMapOf<String, Long>()
            var retriedTransientRound = false
            // Tiny-pool chat must not die on the second message: when every
            // attempt failed transiently (keyless rate limit, timeout, 5xx),
            // wait briefly and run one more round over the same pool. Our
            // own cooldown is not a server mandate; a provider Retry-After
            // longer than the cap is respected instead of waited out.
            suspend fun retryTransientRound(): Boolean {
                // Inside the existing caps, never beyond them: a pool that
                // already spent 3 attempts or the total deadline stays dead.
                // The manual fallback (possibly paid) is never repeated, and
                // a route under a long provider mandate (Retry-After/quota
                // reset) stays out of the round instead of being re-hit early.
                if (retriedTransientRound || mode != TelemetryMode.CHAT || failureClasses.isEmpty() ||
                    failureClasses.any { it !in TRANSIENT_FAILURE_CLASSES } ||
                    attempts >= maxFailoverAttempts || remainingDeadlineMs(failoverStartNanos) <= 0L
                ) return false
                val waitMs = earliestRetryAfterMs ?: transientRetryDelayMs
                // The wait itself must fit inside the total deadline with
                // room for the retry attempt; sleeping past it is pure latency.
                if (waitMs > MAX_TRANSIENT_RETRY_WAIT_MS ||
                    waitMs + 1_000L >= remainingDeadlineMs(failoverStartNanos)
                ) return false
                val retryable = pool.filter { route ->
                    !route.isManualFallback && cooldownKey(route) in triedKeys &&
                        (routeMandateUntilMs[cooldownKey(route)] ?: 0L) <= System.currentTimeMillis() + waitMs
                }
                if (retryable.isEmpty()) return false
                retriedTransientRound = true
                if (waitMs > 0) delay(waitMs)
                retryable.forEach { triedKeys.remove(cooldownKey(it)) }
                triedProviders.clear(); triedCredentials.clear(); skippedProviders.clear()
                failureClasses.clear()
                return true
            }

            while (true) {
            while (attempts < attemptCap(pool)) {
                var remainingMs = remainingDeadlineMs(failoverStartNanos)
                var forceManualFallback = false
                if (remainingMs <= 0L) {
                    // The manual fallback gets its own window: automatic
                    // exhaustion must not silently cancel the last attempt,
                    // and the new window belongs to the manual route only.
                    if (!manualFallbackPending(pool, triedKeys)) {
                        if (last == null) last = FailoverInactivityTimeoutException()
                        break
                    }
                    failoverStartNanos = clockNanos()
                    remainingMs = remainingDeadlineMs(failoverStartNanos)
                    forceManualFallback = true
                }
                val route = (if (forceManualFallback) {
                    pool.firstOrNull { it.isManualFallback && cooldownKey(it) !in triedKeys }
                } else {
                    nextDiversifiedCandidate(pool, triedKeys, triedProviders, triedCredentials)
                }) ?: break
                triedKeys += cooldownKey(route)
                triedProviders += route.provider.id
                triedCredentials += route.credentialId
                attempts++

                select(route, isFallbackAttempt = attempts > 1)
                val startedNanos = clockNanos()
                var firstMeaningfulOutputMs: Long? = null
                var firstReasoningMs: Long? = null
                try {
                    // The failover deadline bounds only the wait for the first
                    // meaningful token, never the whole generation: collect the
                    // upstream stream so TTFT is observable, cancel the attempt
                    // if nothing meaningful arrives within its budget, and let a
                    // committed healthy generation (compression, auxiliary) run
                    // to completion however long it takes.
                    val budgetMs = attemptBudgetMs(route, remainingMs)
                    val handler = StreamChunkHandler(requestModel(route))
                    var assembled = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = emptyList()))
                    var responseMeta: me.rerere.ai.provider.ProviderResponseMetadata? = null
                    var actualModel: String? = null
                    var finishReason: String? = null
                    var responseId: String? = null
                    var mergedUsage: me.rerere.ai.core.TokenUsage? = null
                    // Shared with the watchdog coroutine; progress/commit
                    // and the timeout claim are atomic (StreamWatchdogState).
                    val watchdogState = StreamWatchdogState(startedNanos)
                    val toolCallBuffers = linkedMapOf<String, StreamToolCallAccumulator>()
                    val upstream = resolve(route.provider).streamText(
                        route.provider,
                        messages,
                        params.copy(model = requestModel(route), customHeaders = route.model.customHeaders, customBody = route.model.customBodies),
                    )
                    try {
                        coroutineScope {
                            val scopeJob = coroutineContext.job
                            // Inactivity watchdog: pre-commit it enforces the
                            // per-attempt silence budget; post-commit it only
                            // enforces the generous silence ceiling, so a hung
                            // committed generation cannot hold the lease until
                            // the provider read timeout. Progress renews both.
                            val watchdog = launch(start = CoroutineStart.UNDISPATCHED) {
                                while (true) {
                                    val silenceLimitMs = if (watchdogState.isCommitted()) postCommitInactivityMs else budgetMs
                                    delay(watchdogPollMs(watchdogState.isCommitted(), silenceLimitMs))
                                    if (watchdogState.checkTimeout(
                                            nowNanos = clockNanos(),
                                            budgetMs = budgetMs,
                                            postCommitInactivityMs = postCommitInactivityMs,
                                            preCommitCapMs = maxOf(budgetMs, remainingMs * 4 / 5),
                                        )
                                    ) {
                                        scopeJob.cancel(CancellationException("Failover inactivity deadline exceeded"))
                                        break
                                    }
                                }
                            }
                            try {
                                upstream.collect { chunk ->
                                    if (watchdogState.checkTimeout(
                                            nowNanos = clockNanos(),
                                            budgetMs = budgetMs,
                                            postCommitInactivityMs = postCommitInactivityMs,
                                            preCommitCapMs = maxOf(budgetMs, remainingMs * 4 / 5),
                                        )
                                    ) {
                                        throw FailoverInactivityTimeoutException()
                                    }
                                    if (chunk.isProgressChunk()) watchdogState.progress(clockNanos())
                                    assembled = handler.handle(assembled, chunk)
                                    when (chunk) {
                                        is StreamChunk.ResponseMetadata -> responseMeta = chunk.metadata
                                        is StreamChunk.Usage -> {
                                            val prevUsage = mergedUsage
                                            mergedUsage = if (prevUsage == null) chunk.usage else me.rerere.ai.core.TokenUsage(
                                                promptTokens = maxOf(prevUsage.promptTokens, chunk.usage.promptTokens),
                                                completionTokens = maxOf(prevUsage.completionTokens, chunk.usage.completionTokens),
                                                totalTokens = maxOf(prevUsage.totalTokens, chunk.usage.totalTokens),
                                                cachedTokens = maxOf(prevUsage.cachedTokens, chunk.usage.cachedTokens),
                                            )
                                        }
                                        is StreamChunk.Finish -> {
                                            actualModel = sanitizeObservedModel(chunk.model) ?: actualModel
                                            finishReason = chunk.finishReason
                                            responseId = chunk.responseId
                                        }
                                        is StreamChunk.ReasoningDelta -> {
                                            if (chunk.isReasoningContentChunk() && firstReasoningMs == null) {
                                                firstReasoningMs = elapsedMsSince(startedNanos)
                                            }
                                        }
                                        is StreamChunk.ToolCallStart -> {
                                            val acc = toolCallBuffers.getOrPut(chunk.id) { StreamToolCallAccumulator(chunk.id) }
                                            if (chunk.toolName.isNotEmpty()) acc.name.append(chunk.toolName)
                                        }
                                        is StreamChunk.ToolCallDelta -> {
                                            val acc = toolCallBuffers.getOrPut(chunk.id) { StreamToolCallAccumulator(chunk.id) }
                                            if (chunk.toolNameDelta.isNotEmpty()) acc.name.append(chunk.toolNameDelta)
                                            if (chunk.inputDelta.isNotEmpty()) acc.input.append(chunk.inputDelta)
                                        }
                                        is StreamChunk.ToolCallEnd -> {
                                            val acc = toolCallBuffers[chunk.id]
                                            if (!watchdogState.isCommitted() && acc != null) {
                                                // A tool call only commits once validated.
                                                if (!isValidToolCall(acc.name.toString(), acc.input.toString(), params.tools)) {
                                                    throw InvalidToolCallFailoverException()
                                                }
                                                watchdogState.commit()
                                                firstMeaningfulOutputMs = elapsedMsSince(startedNanos)
                                            }
                                        }
                                        else -> {
                                            if (!watchdogState.isCommitted() && chunk.isMeaningfulOutputChunk() &&
                                                chunk !is StreamChunk.ToolCallStart && chunk !is StreamChunk.ToolCallDelta
                                            ) {
                                                watchdogState.commit()
                                                firstMeaningfulOutputMs = elapsedMsSince(startedNanos)
                                            }
                                        }
                                    }
                                }
                            } finally {
                                watchdog.cancel()
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        // Nothing was emitted to the caller yet, so even a
                        // post-commit silence timeout may fail over.
                        if (watchdogState.isTimedOut()) {
                            throw FailoverInactivityTimeoutException()
                        }
                        throw cancelled
                    }
                    val result = TextGenerationResult(
                        id = responseId.orEmpty(),
                        model = actualModel ?: route.model.modelId,
                        message = assembled.last(),
                        finishReason = finishReason,
                        usage = mergedUsage,
                        metadata = responseMeta,
                    )
                    val totalMs = elapsedMsSince(startedNanos)
                    val meta = result.metadata.mergedWithActualModel(result.model)
                    val invalidTool = result.message.hasInvalidToolCall(params.tools)
                    val emptyOut = !result.message.hasMeaningfulOutput()
                    if (invalidTool || emptyOut) {
                        val semanticClass = if (invalidTool) FailureClass.INVALID_TOOL_CALL else FailureClass.EMPTY_OUTPUT
                        val classification = classifyRoutingFailure(semanticFailure = semanticClass)
                        cooldownUntil[cooldownKey(route)] = System.currentTimeMillis() + classification.cooldownMs
                        inferenceLimiter?.recordFailureSignal(route.provider.id, route.credentialId, route.model.id, classification)
                        report(route, RouteObservation(
                            succeeded = false,
                            durationMs = totalMs,
                            totalLatencyMs = totalMs,
                            httpStatus = meta?.httpStatus,
                            responseMetadata = meta,
                            actualModel = meta?.actualModel,
                            failureClass = semanticClass,
                            cooldownScope = classification.cooldownScope,
                            mode = mode,
                            inputBucket = bucket,
                            emptyOutput = emptyOut && !invalidTool,
                        ))
                        failureClasses += semanticClass
                        last = if (invalidTool) InvalidToolCallFailoverException() else IOException("Provider returned empty response")
                        continue
                    }
                    inferenceLimiter?.clearBackoff(route.provider.id, route.credentialId, route.model.id)
                    val completionTokens = result.usage?.completionTokens?.takeIf { it > 0 }
                    val tps = measuredTps(completionTokens, totalMs)
                    report(route, RouteObservation(
                        succeeded = true,
                        durationMs = totalMs,
                        meaningfulTtftMs = firstMeaningfulOutputMs,
                        reasoningTtftMs = firstReasoningMs,
                        totalLatencyMs = totalMs,
                        completionTokens = completionTokens,
                        outputTokensPerSecond = tps,
                        httpStatus = meta?.httpStatus,
                        responseMetadata = meta,
                        actualModel = meta?.actualModel,
                        mode = mode,
                        inputBucket = bucket,
                    ))
                    return result
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    val totalMs = elapsedMsSince(startedNanos)
                    val httpError = error as? ProviderHttpException
                    val classification = classifyRoutingFailure(
                        error = error,
                        semanticFailure = when (error) {
                            is InvalidToolCallFailoverException -> FailureClass.INVALID_TOOL_CALL
                            is FailoverInactivityTimeoutException, is TimeoutCancellationException -> FailureClass.TIMEOUT
                            else -> null
                        },
                    )
                    report(route, RouteObservation(
                        succeeded = false,
                        durationMs = totalMs,
                        reasoningTtftMs = firstReasoningMs,
                        totalLatencyMs = totalMs,
                        httpStatus = routingFailureCode(error),
                        retryAfterMs = httpError?.retryAfterMs,
                        responseMetadata = httpError?.metadata,
                        failureClass = classification.failureClass,
                        cooldownScope = classification.cooldownScope,
                        mode = mode,
                        inputBucket = bucket,
                    ))
                    if (failed(route, error) == null) throw error
                    failureClasses += classification.failureClass
                    last = error
                    val rateLimit = httpError?.metadata?.rateLimit
                    val mandateMs = listOfNotNull(
                        httpError?.retryAfterMs,
                        rateLimit?.resetRequestsMs?.takeIf { rateLimit.remainingRequests == 0L || rateLimit.remainingRequests == null },
                        rateLimit?.resetTokensMs?.takeIf { rateLimit.remainingTokens == 0L || rateLimit.remainingTokens == null },
                    ).maxOrNull()
                    if (mandateMs != null) {
                        routeMandateUntilMs[cooldownKey(route)] = System.currentTimeMillis() + mandateMs
                    }
                    rateLimitException(error)?.retryAfterMs?.let { wait ->
                        earliestRetryAfterMs = minOf(earliestRetryAfterMs ?: wait, wait)
                    }
                }
            }
            if (!retryTransientRound()) break
            }
            throw IllegalStateException(exhaustedRoutesMessage(last, earliestRetryAfterMs, failureClasses), last)
        } finally {
            if (lease != null) inferenceLimiter.endRealInference(lease)
        }
    }

    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
        val lease = inferenceLimiter?.beginRealInference()
        try {
            var last: Throwable? = null
            var earliestRetryAfterMs: Long? = null
            val bucket = inputSizeBucketForMessages(messages, params.tools.size)
            var failoverStartNanos = clockNanos()
            val pool = eligiblePool(params, messages)
            markExplorationSpent()
            val triedKeys = mutableSetOf<String>()
            val triedProviders = mutableSetOf<Uuid>()
            val triedCredentials = mutableSetOf<String>()
            var attempts = 0
            val failureClasses = mutableListOf<FailureClass>()
            val routeMandateUntilMs = mutableMapOf<String, Long>()
            var retriedTransientRound = false
            // Tiny-pool chat must not die on the second message: when every
            // attempt failed transiently (keyless rate limit, timeout, 5xx),
            // wait briefly and run one more round over the same pool. Our
            // own cooldown is not a server mandate; a provider Retry-After
            // longer than the cap is respected instead of waited out.
            suspend fun retryTransientRound(): Boolean {
                // Inside the existing caps, never beyond them: a pool that
                // already spent 3 attempts or the total deadline stays dead.
                // The manual fallback (possibly paid) is never repeated, and
                // a route under a long provider mandate (Retry-After/quota
                // reset) stays out of the round instead of being re-hit early.
                if (retriedTransientRound || mode != TelemetryMode.CHAT || failureClasses.isEmpty() ||
                    failureClasses.any { it !in TRANSIENT_FAILURE_CLASSES } ||
                    attempts >= maxFailoverAttempts || remainingDeadlineMs(failoverStartNanos) <= 0L
                ) return false
                val waitMs = earliestRetryAfterMs ?: transientRetryDelayMs
                // The wait itself must fit inside the total deadline with
                // room for the retry attempt; sleeping past it is pure latency.
                if (waitMs > MAX_TRANSIENT_RETRY_WAIT_MS ||
                    waitMs + 1_000L >= remainingDeadlineMs(failoverStartNanos)
                ) return false
                val retryable = pool.filter { route ->
                    !route.isManualFallback && cooldownKey(route) in triedKeys &&
                        (routeMandateUntilMs[cooldownKey(route)] ?: 0L) <= System.currentTimeMillis() + waitMs
                }
                if (retryable.isEmpty()) return false
                retriedTransientRound = true
                if (waitMs > 0) delay(waitMs)
                retryable.forEach { triedKeys.remove(cooldownKey(it)) }
                triedProviders.clear(); triedCredentials.clear(); skippedProviders.clear()
                failureClasses.clear()
                return true
            }

            while (true) {
            while (attempts < attemptCap(pool)) {
                var initialRemainingMs = remainingDeadlineMs(failoverStartNanos)
                var forceManualFallback = false
                if (initialRemainingMs <= 0L) {
                    if (!manualFallbackPending(pool, triedKeys)) {
                        if (last == null) last = FailoverInactivityTimeoutException()
                        break
                    }
                    failoverStartNanos = clockNanos()
                    initialRemainingMs = remainingDeadlineMs(failoverStartNanos)
                    forceManualFallback = true
                }
                val route = (if (forceManualFallback) {
                    pool.firstOrNull { it.isManualFallback && cooldownKey(it) !in triedKeys }
                } else {
                    nextDiversifiedCandidate(pool, triedKeys, triedProviders, triedCredentials)
                }) ?: break
                triedKeys += cooldownKey(route)
                triedProviders += route.provider.id
                triedCredentials += route.credentialId
                attempts++

                select(route, isFallbackAttempt = attempts > 1)
                var hasMeaningfulOutput = false
                var firstMeaningfulOutputMs: Long? = null
                var firstReasoningMs: Long? = null
                var responseMeta: me.rerere.ai.provider.ProviderResponseMetadata? = null
                var actualModel: String? = null
                var mergedUsage: me.rerere.ai.core.TokenUsage? = null
                var pendingFinish: StreamChunk.Finish? = null
                val preCommitBuffer = mutableListOf<StreamChunk>()
                val toolCallBuffers = linkedMapOf<String, StreamToolCallAccumulator>()
                // Tool-call chunks are held here until the completed call is
                // validated; an invalid call is never emitted live, before or
                // after commit, with or without declared tools.
                val pendingToolChunks = linkedMapOf<String, MutableList<StreamChunk>>()
                val startedNanos = clockNanos()

                // Shared with the watchdog coroutine; progress/commit
                // and the timeout claim are atomic (StreamWatchdogState).
                val watchdogState = StreamWatchdogState(startedNanos)
                var activeWatchdog: kotlinx.coroutines.Job? = null
                suspend fun flushAndCommit(triggerChunk: StreamChunk? = null) {
                    if (!watchdogState.isCommitted()) {
                        watchdogState.commit()
                        // Watchdog stays: post-commit it enforces the
                        // inactivity ceiling instead of the attempt budget.
                        preCommitBuffer.forEach { emit(it) }
                        preCommitBuffer.clear()
                    }
                    if (triggerChunk != null) emit(triggerChunk)
                }

                try {
                    val upstream = resolve(route.provider).streamText(
                        route.provider,
                        messages,
                        params.copy(model = requestModel(route), customHeaders = route.model.customHeaders, customBody = route.model.customBodies),
                    )
                    // Per-attempt cap: a hung leader fails over within its own
                    // budget instead of burning the whole total deadline.
                    val budgetMs = attemptBudgetMs(route, initialRemainingMs)
                    try {
                        coroutineScope {
                            val scopeJob = coroutineContext.job
                            // Inactivity watchdog: pre-commit the budget is
                            // a silence ceiling renewed by progress chunks,
                            // inside an absolute cap of the remaining total
                            // deadline; post-commit only the generous
                            // inactivity ceiling applies, so a hung stream
                            // dies instead of holding until the read timeout.
                            val watchdog = launch(start = CoroutineStart.UNDISPATCHED) {
                                while (true) {
                                    val silenceLimitMs = if (watchdogState.isCommitted()) postCommitInactivityMs else budgetMs
                                    delay(watchdogPollMs(watchdogState.isCommitted(), silenceLimitMs))
                                    if (watchdogState.checkTimeout(
                                            nowNanos = clockNanos(),
                                            budgetMs = budgetMs,
                                            postCommitInactivityMs = postCommitInactivityMs,
                                            preCommitCapMs = maxOf(budgetMs, initialRemainingMs * 4 / 5),
                                        )
                                    ) {
                                        scopeJob.cancel(CancellationException("Failover inactivity deadline exceeded"))
                                        break
                                    }
                                }
                            }
                            activeWatchdog = watchdog
                            try {
                                upstream.collect { chunk ->
                                    if (watchdogState.checkTimeout(
                                            nowNanos = clockNanos(),
                                            budgetMs = budgetMs,
                                            postCommitInactivityMs = postCommitInactivityMs,
                                            preCommitCapMs = maxOf(budgetMs, initialRemainingMs * 4 / 5),
                                        )
                                    ) {
                                        throw FailoverInactivityTimeoutException()
                                    }
                                    if (chunk.isProgressChunk()) watchdogState.progress(clockNanos())
                                    when (chunk) {
                                        is StreamChunk.ResponseMetadata -> {
                                            responseMeta = chunk.metadata
                                        }
                                        is StreamChunk.Usage -> {
                                            val prevUsage = mergedUsage
                                            mergedUsage = if (prevUsage == null) chunk.usage else me.rerere.ai.core.TokenUsage(
                                                promptTokens = maxOf(prevUsage.promptTokens, chunk.usage.promptTokens),
                                                completionTokens = maxOf(prevUsage.completionTokens, chunk.usage.completionTokens),
                                                totalTokens = maxOf(prevUsage.totalTokens, chunk.usage.totalTokens),
                                                cachedTokens = maxOf(prevUsage.cachedTokens, chunk.usage.cachedTokens),
                                            )
                                            if (watchdogState.isCommitted()) emit(chunk) else preCommitBuffer += chunk
                                        }
                                        is StreamChunk.Finish -> {
                                            actualModel = sanitizeObservedModel(chunk.model) ?: actualModel
                                            pendingFinish = chunk
                                        }
                                        is StreamChunk.ReasoningDelta -> {
                                            if (chunk.isReasoningContentChunk() && firstReasoningMs == null) {
                                                firstReasoningMs = elapsedMsSince(startedNanos)
                                            }
                                            if (watchdogState.isCommitted()) emit(chunk) else preCommitBuffer += chunk
                                        }
                                        is StreamChunk.ToolCallStart -> {
                                            val acc = toolCallBuffers.getOrPut(chunk.id) { StreamToolCallAccumulator(chunk.id) }
                                            if (chunk.toolName.isNotEmpty()) acc.name.append(chunk.toolName)
                                            pendingToolChunks.getOrPut(chunk.id) { mutableListOf() } += chunk
                                        }
                                        is StreamChunk.ToolCallDelta -> {
                                            val acc = toolCallBuffers.getOrPut(chunk.id) { StreamToolCallAccumulator(chunk.id) }
                                            if (chunk.toolNameDelta.isNotEmpty()) acc.name.append(chunk.toolNameDelta)
                                            if (chunk.inputDelta.isNotEmpty()) acc.input.append(chunk.inputDelta)
                                            pendingToolChunks.getOrPut(chunk.id) { mutableListOf() } += chunk
                                        }
                                        is StreamChunk.ToolCallEnd -> {
                                            val acc = toolCallBuffers[chunk.id]
                                            val held = pendingToolChunks.remove(chunk.id).orEmpty()
                                            if (acc != null) {
                                                if (!isValidToolCall(acc.name.toString(), acc.input.toString(), params.tools)) {
                                                    // Invalid call: held chunks are dropped,
                                                    // never emitted. Pre-commit it fails over;
                                                    // post-commit the final check reports it.
                                                    if (!watchdogState.isCommitted()) throw InvalidToolCallFailoverException()
                                                } else {
                                                    hasMeaningfulOutput = true
                                                    if (firstMeaningfulOutputMs == null) {
                                                        firstMeaningfulOutputMs = elapsedMsSince(startedNanos)
                                                    }
                                                    if (!watchdogState.isCommitted()) flushAndCommit()
                                                    held.forEach { emit(it) }
                                                    emit(chunk)
                                                }
                                            }
                                        }
                                        else -> {
                                            if (chunk.isMeaningfulOutputChunk()) {
                                                hasMeaningfulOutput = true
                                                if (firstMeaningfulOutputMs == null) {
                                                    firstMeaningfulOutputMs = elapsedMsSince(startedNanos)
                                                }
                                                flushAndCommit(chunk)
                                            } else {
                                                if (watchdogState.isCommitted()) emit(chunk) else preCommitBuffer += chunk
                                            }
                                        }
                                    }
                                }
                            } finally {
                                watchdog.cancel()
                                activeWatchdog = null
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        currentCoroutineContext().ensureActive()
                        if (watchdogState.isTimedOut()) {
                            // Pre-commit this fails over; post-commit the
                            // partial output stands and the error surfaces.
                            throw FailoverInactivityTimeoutException()
                        }
                        throw cancelled
                    }

                    val totalMs = elapsedMsSince(startedNanos)
                    val mergedMeta = responseMeta.mergedWithActualModel(actualModel)
                    val invalidToolCallIds = toolCallBuffers.filterValues { acc ->
                        !isValidToolCall(acc.name.toString(), acc.input.toString(), params.tools)
                    }.keys
                    // Flush valid tool calls that ended at stream close without
                    // an explicit ToolCallEnd; invalid held chunks are dropped.
                    val validPending = pendingToolChunks.filterKeys { it !in invalidToolCallIds }
                    if (validPending.isNotEmpty()) {
                        hasMeaningfulOutput = true
                        if (firstMeaningfulOutputMs == null) {
                            firstMeaningfulOutputMs = totalMs
                        }
                        if (!watchdogState.isCommitted()) flushAndCommit()
                        validPending.values.forEach { held -> held.forEach { emit(it) } }
                    }
                    pendingToolChunks.clear()
                    val hasInvalidToolCall = invalidToolCallIds.isNotEmpty()
                    if (hasInvalidToolCall) {
                        val classification = classifyRoutingFailure(semanticFailure = FailureClass.INVALID_TOOL_CALL)
                        cooldownUntil[cooldownKey(route)] = System.currentTimeMillis() + classification.cooldownMs
                        inferenceLimiter?.recordFailureSignal(route.provider.id, route.credentialId, route.model.id, classification)
                        report(route, RouteObservation(
                            succeeded = false,
                            durationMs = totalMs,
                            totalLatencyMs = totalMs,
                            reasoningTtftMs = firstReasoningMs,
                            httpStatus = mergedMeta?.httpStatus,
                            responseMetadata = mergedMeta,
                            actualModel = mergedMeta?.actualModel,
                            failureClass = FailureClass.INVALID_TOOL_CALL,
                            cooldownScope = classification.cooldownScope,
                            mode = mode,
                            inputBucket = bucket,
                        ))
                        if (!watchdogState.isCommitted()) {
                            preCommitBuffer.clear()
                            failureClasses += FailureClass.INVALID_TOOL_CALL
                            last = InvalidToolCallFailoverException()
                            continue
                        }
                        pendingFinish?.let { emit(it) }
                        return@flow
                    }

                    if (!hasMeaningfulOutput) {
                        val classification = classifyRoutingFailure(semanticFailure = FailureClass.EMPTY_OUTPUT)
                        cooldownUntil[cooldownKey(route)] = System.currentTimeMillis() + classification.cooldownMs
                        inferenceLimiter?.recordFailureSignal(route.provider.id, route.credentialId, route.model.id, classification)
                        report(route, RouteObservation(
                            succeeded = false,
                            durationMs = totalMs,
                            totalLatencyMs = totalMs,
                            reasoningTtftMs = firstReasoningMs,
                            httpStatus = mergedMeta?.httpStatus,
                            responseMetadata = mergedMeta,
                            actualModel = mergedMeta?.actualModel,
                            failureClass = FailureClass.EMPTY_OUTPUT,
                            cooldownScope = classification.cooldownScope,
                            mode = mode,
                            inputBucket = bucket,
                            emptyOutput = true,
                        ))
                        if (!watchdogState.isCommitted()) {
                            preCommitBuffer.clear()
                            failureClasses += FailureClass.EMPTY_OUTPUT
                            last = IOException("Provider returned empty response")
                            continue
                        }
                        pendingFinish?.let { emit(it) }
                        return@flow
                    }

                    inferenceLimiter?.clearBackoff(route.provider.id, route.credentialId, route.model.id)
                    pendingFinish?.let { emit(it) }
                    val completionTokens = mergedUsage?.completionTokens?.takeIf { it > 0 }
                    val genWindowMs = (totalMs - (firstMeaningfulOutputMs ?: firstReasoningMs ?: 0L)).coerceAtLeast(1L)
                    val tps = measuredTps(completionTokens, genWindowMs)
                    report(route, RouteObservation(
                        succeeded = true,
                        durationMs = firstMeaningfulOutputMs ?: totalMs,
                        meaningfulTtftMs = firstMeaningfulOutputMs,
                        reasoningTtftMs = firstReasoningMs,
                        totalLatencyMs = totalMs,
                        completionTokens = completionTokens,
                        outputTokensPerSecond = tps,
                        httpStatus = mergedMeta?.httpStatus,
                        responseMetadata = mergedMeta,
                        actualModel = mergedMeta?.actualModel,
                        mode = mode,
                        inputBucket = bucket,
                    ))
                    return@flow
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    val totalMs = elapsedMsSince(startedNanos)
                    val httpError = error as? ProviderHttpException
                    val semanticOverride = when (error) {
                        is InvalidToolCallFailoverException -> FailureClass.INVALID_TOOL_CALL
                        is FailoverInactivityTimeoutException, is TimeoutCancellationException -> FailureClass.TIMEOUT
                        else -> null
                    }
                    val classification = classifyRoutingFailure(
                        error = error,
                        semanticFailure = semanticOverride,
                    )
                    report(route, RouteObservation(
                        succeeded = false,
                        durationMs = totalMs,
                        totalLatencyMs = totalMs,
                        reasoningTtftMs = firstReasoningMs,
                        httpStatus = routingFailureCode(error),
                        retryAfterMs = httpError?.retryAfterMs,
                        responseMetadata = httpError?.metadata ?: responseMeta,
                        failureClass = classification.failureClass,
                        cooldownScope = classification.cooldownScope,
                        mode = mode,
                        inputBucket = bucket,
                    ))
                    if (watchdogState.isCommitted()) throw error
                    preCommitBuffer.clear()
                    if (failed(route, error) == null) throw error
                    failureClasses += classification.failureClass
                    last = error
                    val rateLimit = httpError?.metadata?.rateLimit
                    val mandateMs = listOfNotNull(
                        httpError?.retryAfterMs,
                        rateLimit?.resetRequestsMs?.takeIf { rateLimit.remainingRequests == 0L || rateLimit.remainingRequests == null },
                        rateLimit?.resetTokensMs?.takeIf { rateLimit.remainingTokens == 0L || rateLimit.remainingTokens == null },
                    ).maxOrNull()
                    if (mandateMs != null) {
                        routeMandateUntilMs[cooldownKey(route)] = System.currentTimeMillis() + mandateMs
                    }
                    rateLimitException(error)?.retryAfterMs?.let { wait ->
                        earliestRetryAfterMs = minOf(earliestRetryAfterMs ?: wait, wait)
                    }
                }
            }
            if (!retryTransientRound()) break
            }
            throw IllegalStateException(exhaustedRoutesMessage(last, earliestRetryAfterMs, failureClasses), last)
        } finally {
            if (lease != null) inferenceLimiter.endRealInference(lease)
        }
    }
}
