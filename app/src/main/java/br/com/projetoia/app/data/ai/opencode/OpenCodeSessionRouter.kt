package br.com.projetoia.app.data.ai.opencode

import br.com.projetoia.app.data.ai.CooldownScope
import br.com.projetoia.app.data.ai.FailureClass
import br.com.projetoia.app.data.ai.FreeRoute
import br.com.projetoia.app.data.ai.InferenceActivityLimiter
import br.com.projetoia.app.data.ai.ModelSelectionMode
import br.com.projetoia.app.data.ai.measuredTps
import br.com.projetoia.app.data.ai.PROGRAMMING_MIN_CONTEXT_TOKENS
import br.com.projetoia.app.data.ai.PROGRAMMING_MIN_OUTPUT_TOKENS
import br.com.projetoia.app.data.ai.ProgrammingRankingRequest
import br.com.projetoia.app.data.ai.RouteBlockReason
import br.com.projetoia.app.data.ai.RouteObservation
import br.com.projetoia.app.data.ai.TelemetryMode
import br.com.projetoia.app.data.ai.classifyRoutingFailure
import br.com.projetoia.app.data.ai.estimateInputTokensWithMargin
import br.com.projetoia.app.data.ai.estimateMessageTokensRaw
import br.com.projetoia.app.data.ai.estimateToolDefinitionTokensRaw
import br.com.projetoia.app.data.ai.evaluateProgrammingRouteBlockReason
import br.com.projetoia.app.data.ai.hasInvalidToolCall
import br.com.projetoia.app.data.ai.hasMeaningfulOutput
import br.com.projetoia.app.data.ai.inputSizeBucketForTokens
import br.com.projetoia.app.data.ai.isProvenContextFailure
import br.com.projetoia.app.data.ai.mergedWithActualModel
import br.com.projetoia.app.data.ai.rankProgrammingRoutes
import br.com.projetoia.app.data.ai.readableFallbackDescription
import br.com.projetoia.app.data.ai.resolvedCredentials
import br.com.projetoia.app.data.ai.routingFailureCode
import br.com.projetoia.app.data.datastore.Settings
import java.io.IOException
import java.math.BigDecimal
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderHttpException
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid

/**
 * Per-attempt deadline cap for one OpenCode step (spec 15.2: 120s per attempt).
 * Attempts share the per-step budget below, so up to 3 attempts can never
 * overrun the gateway's 300s request timeout while spending quota.
 */
internal const val OPENCODE_STEP_FAILOVER_DEADLINE_MS = 120_000L

/** Per-step budget shared by all attempts: gateway timeout minus a safety margin. */
internal const val OPENCODE_STEP_DEADLINE_MS = OpenCodeConfig.REQUEST_TIMEOUT_MS - 5_000L
internal const val OPENCODE_MAX_STEP_ATTEMPTS = 3

/**
 * Steps a session-failed route stays out before it may return on its own
 * (it returns sooner once another route succeeds, and immediately as a
 * last resort when the pool would otherwise be empty).
 */
internal const val OPENCODE_SESSION_FAILURE_RETURN_AFTER_STEPS = 3

/** Budget for the next attempt: the per-attempt cap bounded by what is left of the step. */
internal fun openCodeAttemptBudgetMs(remainingStepMs: Long, attemptCapMs: Long): Long =
    minOf(attemptCapMs, remainingStepMs).coerceAtLeast(0L)

/** Why an OpenCode session switched away from its fixed route. */
internal enum class SessionSwitchReason {
    NONE,
    FAILURE,
    QUOTA,
    CONTEXT,
    INVALIDATION,
}

/**
 * Per-step numeric/status telemetry for an OpenCode session.
 * Contains ONLY metadata (IDs, token counts, timings, failure/switch enums) —
 * NEVER prompts, project code, tool arguments/outputs, or API keys.
 */
internal data class OpenCodeStepTelemetry(
    val stepIndex: Int,
    val providerId: Uuid,
    val modelId: Uuid,
    val credentialId: String,
    val isSmallModel: Boolean,
    val switchReason: SessionSwitchReason,
    val estimatedInputTokens: Int,
    val reservedOutputTokens: Int,
    val requiredContextTokens: Int,
    val latencyMs: Long,
    val succeeded: Boolean,
    val failureClass: FailureClass? = null,
    val emittedToolCalls: Int = 0,
    val completionTokens: Int? = null,
)

internal data class OpenCodeSessionPlan(
    val primary: FreeRoute,
    val fallbacks: List<FreeRoute>,
    val smallModel: FreeRoute,
    val pinnedMode: Boolean,
) {
    /**
     * Only the primary and the small_model slot are exposed to OpenCode.
     * Fallbacks stay internal to the session router: OpenCode must not be
     * able to pick one by itself, switching only happens through ranking.
     */
    val openCodeModels: List<OpenCodeModel>
        get() = listOf(primary, smallModel)
            .distinctBy { it.model.id }
            .map { route ->
                OpenCodeModel(
                    id = route.model.id.toString(),
                    name = route.model.displayName.ifBlank { route.model.modelId },
                    contextLength = route.model.contextLength,
                    maxOutputTokens = route.model.maxOutputTokens,
                )
            }

    val smallModelId: String get() = smallModel.model.id.toString()
}

/**
 * Estimates real input tokens for an OpenCode step, including conversation messages,
 * previous tool outputs, attachments, and full declared tool JSON schemas.
 * The raw chars/4 estimate carries the shared safety margin: code and JSON
 * tokenize denser than 4 chars/token, so an unmargined estimate would admit
 * routes whose known window does not actually fit the step.
 * Never logs or stores content.
 */
internal fun estimateOpenCodeStepInputTokens(
    messages: List<UIMessage>,
    tools: List<Tool>,
): Int = estimateInputTokensWithMargin(
    estimateMessageTokensRaw(messages) + estimateToolDefinitionTokensRaw(tools),
)

/**
 * Context-suspect includes generic 400/422 (provider bodies are discarded,
 * so overflow cannot be proven). A generic 400/422 must NOT ban the session
 * to windows >= the failed route's: schema/capability rejections are just
 * as likely. It excludes only that route, with a floor of the step's
 * estimated required context — which every ranked candidate already meets.
 */
internal fun isContextSuspectFailure(error: Throwable, httpStatus: Int?): Boolean =
    httpStatus == 400 || httpStatus == 422 || isProvenContextFailure(error, httpStatus)

/** Session floor earned by one failure; see [isProvenContextFailure]. */
internal fun contextFloorForFailure(
    provenContext: Boolean,
    failedContextLength: Int?,
    requiredContextTokens: Int,
): Int = if (provenContext) {
    maxOf(failedContextLength ?: requiredContextTokens, requiredContextTokens)
} else {
    requiredContextTokens
}

/**
 * The floor does not persist past a proven reduction of the estimated
 * context (compaction): once a step's required context drops below the
 * required context at the failure that set the floor, the floor clears
 * instead of banning smaller windows for the rest of the session.
 */
internal fun decayedContextFailureFloor(
    floorTokens: Int,
    floorBasisRequiredTokens: Int,
    currentRequiredTokens: Int,
): Int = if (floorTokens <= 0 || currentRequiredTokens < floorBasisRequiredTokens) {
    0
} else {
    floorTokens
}

/**
 * Context-failover floor: after a context failure on a route with a known
 * window, only routes whose known window is at least that large may be
 * tried. A smaller or unknown window is never attempted for the same step
 * (or a later step of the session, where the history only grows).
 */
internal fun contextFloorAllows(candidateContextLength: Int?, floorTokens: Int): Boolean =
    floorTokens <= 0 || (candidateContextLength != null && candidateContextLength >= floorTokens)

internal fun mapBlockReasonToSwitchReason(reason: RouteBlockReason): SessionSwitchReason = when (reason) {
    RouteBlockReason.INSUFFICIENT_CONTEXT,
    RouteBlockReason.UNKNOWN_CONTEXT_FOR_REQUIREMENT,
    RouteBlockReason.INSUFFICIENT_OUTPUT_TOKENS,
    RouteBlockReason.UNKNOWN_OUTPUT_TOKENS -> SessionSwitchReason.CONTEXT
    RouteBlockReason.QUOTA_EXHAUSTED,
    RouteBlockReason.ROUTE_IN_COOLDOWN,
    RouteBlockReason.CREDENTIAL_IN_COOLDOWN -> SessionSwitchReason.QUOTA
    else -> SessionSwitchReason.INVALIDATION
}

/**
 * Canonical JSON rendering for semantic tool-call comparison: object keys
 * sorted and properly escaped, numbers normalized so equivalent spellings
 * (1, 1.0, 1e2 vs 100) share one signature while strings stay distinct
 * from numbers.
 */
private fun canonicalToolInput(input: String): String {
    // Own escaper: JsonPrimitive.toString() does not guarantee that control
    // characters in keys/strings are escaped, so a key holding a literal
    // newline could render identically to a different key. Escape every
    // quote, backslash and control character explicitly.
    fun renderString(value: String): String = buildString(value.length + 2) {
        append('"')
        for (char in value) {
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char < ' ') {
                    append("\\u")
                    append(char.code.toString(16).padStart(4, '0'))
                } else {
                    append(char)
                }
            }
        }
        append('"')
    }
    // A literal control character inside a JSON string is invalid JSON, but
    // a lenient parse would silently equate it with the escaped spelling of
    // a different input. Such input keeps a raw identity instead.
    fun hasLiteralControlCharInString(text: String): Boolean {
        var inString = false
        var escaped = false
        for (char in text) {
            when {
                escaped -> escaped = false
                inString && char == '\\' -> escaped = true
                char == '"' -> inString = !inString
                inString && char < ' ' -> return true
            }
        }
        return false
    }
    fun renderNumber(content: String): String {
        val normalized = runCatching { BigDecimal(content).stripTrailingZeros() }.getOrNull()
            ?: return content
        val plain = normalized.toPlainString()
        // Guard against absurd exponents expanding into huge strings; the
        // scientific form of a stripped BigDecimal is already canonical.
        return if (plain.length <= 64) plain else normalized.toString()
    }
    fun render(element: JsonElement): String = when (element) {
        is JsonObject -> element.entries.sortedBy { it.key }
            .joinToString(",", "{", "}") { (key, value) ->
                renderString(key) + ":" + render(value)
            }
        is JsonArray -> element.joinToString(",", "[", "]") { render(it) }
        is JsonPrimitive -> if (element.isString) {
            renderString(element.content)
        } else {
            when (element.content) {
                "true", "false", "null" -> element.content
                else -> renderNumber(element.content)
            }
        }
    }
    if (hasLiteralControlCharInString(input)) return "raw:" + input.trim()
    val parsed = runCatching { Json.parseToJsonElement(input) }.getOrNull()
    // The raw: prefix can never start a canonical rendering, so unparseable
    // input never collides with the canonical form of a different input.
    return parsed?.let(::render) ?: ("raw:" + input.trim())
}

/**
 * Semantic identity of one tool call: same tool + same arguments, whatever
 * tool-call id the provider minted this time. Only an immediate repeat
 * (doom loop, no progress since) is blocked; re-reading the same file
 * after another executed step is legitimate and allowed.
 */
internal fun toolCallSignature(toolName: String, input: String): String =
    toolName.length.toString() + ":" + toolName + "\n" + canonicalToolInput(input)

/**
 * Session-scoped router for OpenCode's loopback gateway:
 * - Freezes primary, fallbacks, and small_model at session start via [rankProgrammingRoutes].
 * - Keeps primary fixed across steps unless failure, quota, context/output, or invalidation occurs.
 * - Never allows OpenCode to switch to an arbitrary model without going through ranking.
 * - Estimates real input + output context per step before dispatching.
 * - Records content-free telemetry per step.
 * - Failover happens strictly BEFORE returning a step response / emitting a tool call to OpenCode;
 *   already-executed tool calls are never repeated.
 */
internal class OpenCodeSessionRouter(
    private val settingsProvider: suspend () -> Settings,
    private val resolveProvider: (ProviderSetting) -> Provider<ProviderSetting>,
    private val status: MutableStateFlow<String?>,
    private val task: String,
    private val selectedModelId: Uuid?,
    private val conversationId: Uuid,
    private val observe: suspend (FreeRoute, RouteObservation) -> Unit = { _, _ -> },
    private val inferenceLimiter: InferenceActivityLimiter = InferenceActivityLimiter(),
    private val now: () -> Long = System::currentTimeMillis,
    private val clockNanos: () -> Long = System::nanoTime,
    private val maxStepAttempts: Int = OPENCODE_MAX_STEP_ATTEMPTS,
    private val attemptDeadlineMs: Long = OPENCODE_STEP_FAILOVER_DEADLINE_MS,
    private val stepDeadlineMs: Long = OPENCODE_STEP_DEADLINE_MS,
) {
    private val planRef = AtomicReference<OpenCodeSessionPlan?>()
    private val activeMainRef = AtomicReference<FreeRoute?>()
    private val activeRouteRef = AtomicReference<FreeRoute?>()
    private val stepCounter = AtomicInteger(0)
    private val emittedToolCallIds = mutableSetOf<String>()
    private val executedToolCallIds = mutableSetOf<String>()
    // Doom-loop scope only: signatures emitted by the immediately previous
    // successful step of each slot, replaced (never accumulated) per step.
    private var lastEmittedMainSignatures = emptySet<String>()
    private var lastEmittedSmallSignatures = emptySet<String>()
    // The gateway may deliver parallel requests (main + small_model); steps
    // are serialized so session state below is read and written atomically.
    private val stepMutex = Mutex()
    private val blockedCredentials = mutableSetOf<String>()
    // Session failure memory, never a permanent ban: a route that failed is
    // kept out of the immediate retry, then returns to the candidate pool
    // after a later success by another route or after
    // OPENCODE_SESSION_FAILURE_RETURN_AFTER_STEPS steps. If excluding it
    // would empty the pool, it is used as a last resort instead of failing
    // the step (a single transient timeout/empty must not brick a session).
    private data class SessionRouteFailure(
        val failedAtStep: Int,
        val successesAtFailure: Int,
    )

    private val sessionFailedRoutes = mutableMapOf<String, SessionRouteFailure>()
    private var sessionSuccessCount = 0
    // Largest known window that already failed this session for context.
    // Failover (this step and later steps, whose history only grows) never
    // tries a smaller or unknown window than the one that failed.
    private var contextFailureFloorTokens = 0
    // Required context of the step that set the floor; a later step whose
    // estimate drops below it (compaction) clears the floor.
    private var contextFailureFloorBasisTokens = 0
    private val stepTelemetryLog = CopyOnWriteArrayList<OpenCodeStepTelemetry>()

    val activeRoute: FreeRoute? get() = activeRouteRef.get()
    val stepTelemetry: List<OpenCodeStepTelemetry> get() = stepTelemetryLog.toList()

    suspend fun initializeSession(): OpenCodeSessionPlan {
        val settings = settingsProvider()
        val selectionMode = settings.freeRouter.selectionMode
        val preferred = if (selectionMode == ModelSelectionMode.AUTO) null else selectedModelId
        val decision = settings.rankProgrammingRoutes(
            ProgrammingRankingRequest(
                task = task,
                preferredModelId = preferred,
                selectionMode = selectionMode,
                now = now(),
            ),
        )
        val primary = decision.primary?.route
            ?: error("Nenhuma IA gratuita aprovada passou na verificação agente de ferramentas. Verifique as chaves e o catálogo.")
        val smallModel = decision.smallModelRoute ?: primary
        val fallbacks = decision.routes.drop(1)
        val plan = OpenCodeSessionPlan(
            primary = primary,
            fallbacks = fallbacks,
            smallModel = smallModel,
            pinnedMode = selectionMode == ModelSelectionMode.PINNED,
        )
        planRef.set(plan)
        activeMainRef.set(primary)
        activeRouteRef.set(primary)
        return plan
    }

    private fun routeKey(route: FreeRoute): String =
        "${route.provider.id}:${route.model.id}:${route.credentialId}"

    /** True while [key] is still in its post-failure exclusion window. */
    private fun isSessionRouteExcluded(key: String, currentStep: Int): Boolean {
        val failure = sessionFailedRoutes[key] ?: return false
        val returned = sessionSuccessCount > failure.successesAtFailure ||
            currentStep - failure.failedAtStep >= OPENCODE_SESSION_FAILURE_RETURN_AFTER_STEPS
        if (returned) sessionFailedRoutes.remove(key)
        return !returned
    }

    private fun recordSessionRouteFailure(route: FreeRoute, currentStep: Int) {
        sessionFailedRoutes[routeKey(route)] = SessionRouteFailure(
            failedAtStep = currentStep,
            successesAtFailure = sessionSuccessCount,
        )
    }

    private fun revalidateRoute(
        settings: Settings,
        route: FreeRoute,
        requestSpec: ProgrammingRankingRequest,
    ): Pair<FreeRoute?, RouteBlockReason?> {
        val fullProvider = settings.providers.firstOrNull { it.id == route.provider.id }
            ?: return null to RouteBlockReason.PROVIDER_DISABLED
        val liveModel = fullProvider.models.firstOrNull { it.id == route.model.id }
            ?: return null to RouteBlockReason.RETIRED_FROM_CATALOG
        val credential = fullProvider.resolvedCredentials().firstOrNull { it.credentialId == route.credentialId }
            ?: return null to RouteBlockReason.MISSING_CREDENTIAL
        if (credential.credentialId in blockedCredentials) {
            return null to RouteBlockReason.CREDENTIAL_IN_COOLDOWN
        }
        val blockReason = settings.evaluateProgrammingRouteBlockReason(
            fullProvider = fullProvider,
            credential = credential,
            model = liveModel,
            request = requestSpec,
        )
        if (blockReason != null) return null to blockReason
        return route.copy(provider = credential.provider, model = liveModel) to null
    }

    suspend fun completeStep(request: OpenAiBridgeRequest): TextGenerationResult {
        // The step clock starts at entry, BEFORE the mutex: time queued
        // behind a parallel step consumes this step's budget, so a queued
        // request can never wait out the gateway timeout and then spend a
        // fresh budget (and quota) on a result the gateway already dropped.
        val stepEntryNanos = clockNanos()
        return stepMutex.withLock { completeStepLocked(request, stepEntryNanos) }
    }

    private suspend fun completeStepLocked(
        request: OpenAiBridgeRequest,
        stepEntryNanos: Long,
    ): TextGenerationResult {
        fun elapsedStepMs(): Long =
            ((clockNanos() - stepEntryNanos) / 1_000_000L).coerceAtLeast(0L)
        if (elapsedStepMs() >= stepDeadlineMs) {
            // Queueing consumed the whole budget: never call a provider.
            throw IllegalStateException(
                "Passo do OpenCode excedeu o prazo aguardando na fila da sessão. Nenhum provedor foi chamado.",
            )
        }
        val plan = planRef.get() ?: initializeSession()
        return inferenceLimiter.withRealInference {
            val settings = settingsProvider()
            val stepNow = now()
            val stepNum = stepCounter.incrementAndGet()

            // Track executed tool-call ids for the whole session (an id must
            // never repeat), but scope semantic duplication to the doom
            // loop: only the most recently executed batch, with no progress
            // since. A user turn or a text-only assistant step after that
            // batch is progress and clears it, so re-reading a file after
            // editing it (or in a new turn) stays legitimate.
            var lastExecutedSignatures = emptySet<String>()
            request.messages.forEach { message ->
                val executedHere = message.getTools().filter { it.output.isNotEmpty() }
                executedHere.forEach { tool ->
                    if (tool.toolCallId.isNotBlank()) executedToolCallIds += tool.toolCallId
                }
                when {
                    executedHere.isNotEmpty() -> lastExecutedSignatures =
                        executedHere.map { toolCallSignature(it.toolName, it.input) }.toSet()
                    message.role == MessageRole.USER -> lastExecutedSignatures = emptySet()
                    message.role == MessageRole.ASSISTANT && message.toText().isNotBlank() ->
                        lastExecutedSignatures = emptySet()
                }
            }

            val needsVision = request.messages.any { m ->
                m.parts.any { it is UIMessagePart.Image } ||
                    m.getTools().any { t -> t.output.any { it is UIMessagePart.Image } }
            }
            val estimatedInput = estimateOpenCodeStepInputTokens(request.messages, request.tools)
            val reservedOutput = (request.maxTokens ?: PROGRAMMING_MIN_OUTPUT_TOKENS).coerceIn(512, 8_192)
            val requiredContext = maxOf(PROGRAMMING_MIN_CONTEXT_TOKENS, estimatedInput + reservedOutput)
            contextFailureFloorTokens = decayedContextFailureFloor(
                contextFailureFloorTokens,
                contextFailureFloorBasisTokens,
                requiredContext,
            )
            if (contextFailureFloorTokens == 0) contextFailureFloorBasisTokens = 0
            val requiredOutput = request.maxTokens?.coerceAtMost(8_192) ?: PROGRAMMING_MIN_OUTPUT_TOKENS
            val bucket = inputSizeBucketForTokens(estimatedInput)

            // OpenCode cannot switch models arbitrarily: only the session's approved small_model
            // slot is recognized; all other requests remain anchored on the session's fixed primary.
            val requestedUuid = runCatching { Uuid.parse(request.model.substringAfterLast('/')) }.getOrNull()
            val isSmallModelSlot = !plan.pinnedMode &&
                requestedUuid != null &&
                requestedUuid == plan.smallModel.model.id &&
                plan.smallModel.model.id != plan.primary.model.id

            val pinnedNow = plan.pinnedMode || settings.freeRouter.selectionMode == ModelSelectionMode.PINNED
            val rankingSpec = ProgrammingRankingRequest(
                task = task,
                preferredModelId = if (pinnedNow) plan.primary.model.id else null,
                selectionMode = if (pinnedNow) ModelSelectionMode.PINNED else settings.freeRouter.selectionMode,
                requireVision = needsVision,
                requiredContextTokens = maxOf(requiredContext, contextFailureFloorTokens),
                requiredOutputTokens = requiredOutput,
                now = stepNow,
            )

            val anchorRoute = if (isSmallModelSlot) plan.smallModel else (activeMainRef.get() ?: plan.primary)
            val (liveAnchor, anchorBlockReason) = revalidateRoute(settings, anchorRoute, rankingSpec)

            // A route still inside its post-failure exclusion window is not
            // retried as the anchor (pinned mode excepted: pinning is the
            // user's explicit choice and never switches silently). It is
            // kept as a last resort if the pool would otherwise be empty.
            val anchorFailedInSession =
                !pinnedNow && isSessionRouteExcluded(routeKey(anchorRoute), stepNum)
            var initialSwitchReason = SessionSwitchReason.NONE
            val stepCandidates = mutableListOf<FreeRoute>()
            var lastResortCandidate: FreeRoute? = null
            if (liveAnchor != null && !anchorFailedInSession) {
                stepCandidates += liveAnchor
            } else if (liveAnchor != null && anchorFailedInSession) {
                initialSwitchReason = SessionSwitchReason.FAILURE
                lastResortCandidate = liveAnchor
            } else {
                initialSwitchReason = anchorBlockReason?.let(::mapBlockReasonToSwitchReason)
                    ?: SessionSwitchReason.INVALIDATION
                if (pinnedNow) {
                    error("Modelo fixado indisponível para este passo (${anchorBlockReason?.readableFallbackDescription() ?: "bloqueado"}). Nenhum outro modelo foi usado.")
                }
            }

            if (!pinnedNow) {
                // Append valid fixed fallbacks from the session plan (respecting session order).
                val fixedPool = if (isSmallModelSlot) {
                    listOf(plan.primary) + plan.fallbacks
                } else {
                    plan.fallbacks
                }
                fixedPool.forEach { candidate ->
                    if (stepCandidates.any { routeKey(it) == routeKey(candidate) }) return@forEach
                    val (live, _) = revalidateRoute(settings, candidate, rankingSpec)
                    if (live == null) return@forEach
                    if (isSessionRouteExcluded(routeKey(candidate), stepNum)) {
                        if (lastResortCandidate == null) lastResortCandidate = live
                    } else {
                        stepCandidates += live
                    }
                }
                // Re-rank through ProgrammingRanking after a session failure, or
                // when fixed candidates are exhausted/insufficient (e.g. context
                // grew past all fixed routes) — never picking unranked routes.
                // Routes still in their exclusion window stay out of the pool
                // and are only kept as a last resort.
                if (stepCandidates.isEmpty() || anchorFailedInSession) {
                    val reranked = settings.rankProgrammingRoutes(rankingSpec)
                    reranked.routes.forEach { candidate ->
                        if (stepCandidates.any { routeKey(it) == routeKey(candidate) }) return@forEach
                        if (isSessionRouteExcluded(routeKey(candidate), stepNum)) {
                            if (lastResortCandidate == null &&
                                candidate.credentialId !in blockedCredentials
                            ) {
                                lastResortCandidate = candidate
                            }
                            return@forEach
                        }
                        stepCandidates += candidate
                    }
                }
            }

            // Pool exhaustion beats exclusion: the excluded route rides as
            // the tail candidate, reached only if every eligible route fails
            // (or none exists), so one transient failure never bricks the
            // session and the failed anchor is never the immediate retry.
            val lastResort = lastResortCandidate
            if (!pinnedNow && lastResort != null &&
                stepCandidates.none { routeKey(it) == routeKey(lastResort) }
            ) {
                stepCandidates += lastResort
            }
            if (stepCandidates.isEmpty()) {
                error("Nenhuma API gratuita autorizada compatível para este passo (contexto necessário: $requiredContext tokens).")
            }

            // Execute step with diversified failover strictly BEFORE returning any tool call to OpenCode.
            val triedKeys = mutableSetOf<String>()
            val triedProviders = mutableSetOf<Uuid>()
            val triedCredentials = mutableSetOf<String>()
            var attempts = 0
            fun remainingStepMs(): Long = stepDeadlineMs - elapsedStepMs()
            var lastError: Throwable? = null
            var effectiveSwitchReason = initialSwitchReason

            while (attempts < maxStepAttempts) {
                if (attempts > 0 && !pinnedNow) {
                    // Re-rank after failure with fresh settings/telemetry instead
                    // of blindly walking the frozen pool; failed routes stay out.
                    val freshSettings = settingsProvider()
                    val reranked = freshSettings.rankProgrammingRoutes(
                        rankingSpec.copy(
                            now = now(),
                            requiredContextTokens = maxOf(
                                rankingSpec.requiredContextTokens,
                                contextFailureFloorTokens,
                            ),
                        ),
                    )
                    reranked.routes.forEach { candidate ->
                        val key = routeKey(candidate)
                        if (isSessionRouteExcluded(key, stepNum) || key in triedKeys) return@forEach
                        if (candidate.credentialId in blockedCredentials) return@forEach
                        if (!contextFloorAllows(candidate.model.contextLength, contextFailureFloorTokens)) {
                            return@forEach
                        }
                        if (stepCandidates.none { routeKey(it) == key }) {
                            stepCandidates += candidate
                        }
                    }
                }
                // Shared step budget: a new attempt only starts while budget remains,
                // and each attempt is capped by both the per-attempt deadline and
                // what is left of the step, so attempts cannot stack past the gateway.
                // Pinned mode has no failover to protect, so its single
                // attempt may use the whole remaining step budget instead of
                // the 120s failover cap killing a legitimate long generation.
                val attemptCapMs = if (pinnedNow) stepDeadlineMs else attemptDeadlineMs
                val attemptBudgetMs = openCodeAttemptBudgetMs(remainingStepMs(), attemptCapMs)
                if (attemptBudgetMs <= 0L) break
                val remaining = stepCandidates.filter { candidate ->
                    routeKey(candidate) !in triedKeys && candidate.credentialId !in blockedCredentials &&
                        contextFloorAllows(candidate.model.contextLength, contextFailureFloorTokens)
                }
                if (remaining.isEmpty()) break
                val route = if (attempts == 0) {
                    remaining.first()
                } else {
                    remaining.firstOrNull { it.provider.id !in triedProviders && it.credentialId !in triedCredentials }
                        ?: remaining.firstOrNull { it.credentialId !in triedCredentials }
                        ?: remaining.first()
                }
                triedKeys += routeKey(route)
                triedProviders += route.provider.id
                triedCredentials += route.credentialId
                attempts++

                if (attempts > 1 && effectiveSwitchReason == SessionSwitchReason.NONE) {
                    effectiveSwitchReason = SessionSwitchReason.FAILURE
                }

                val modelName = route.model.displayName.ifBlank { route.model.modelId }
                status.value = "OpenCode · ${route.provider.name} · $modelName"
                val startedNanos = clockNanos()
                try {
                    val requestModel = route.model.copy(
                        abilities = (route.model.abilities + ModelAbility.TOOL).distinct(),
                        contextLength = requiredContext,
                        inputModalities = if (needsVision) listOf(Modality.TEXT, Modality.IMAGE) else listOf(Modality.TEXT),
                    )
                    val result = withTimeout(attemptBudgetMs) {
                        resolveProvider(route.provider).generateText(
                            route.provider,
                            request.messages,
                            TextGenerationParams(
                                model = requestModel,
                                tools = request.tools,
                                maxTokens = request.maxTokens,
                                sessionId = conversationId.toString(),
                                customHeaders = route.model.customHeaders,
                                customBody = route.model.customBodies,
                            ),
                        )
                    }
                    val latencyMs = ((clockNanos() - startedNanos) / 1_000_000L).coerceAtLeast(1L)
                    val meta = result.metadata.mergedWithActualModel(result.model)
                    val returnedTools = result.message.getTools()
                    // Doom-loop guard, scoped to no-progress repetition: same
                    // tool-call id as an emitted/executed call (ids never
                    // repeat), the same tool + arguments as the immediately
                    // previous executed batch or the previous emitted step of
                    // this slot, or the same call twice in one response.
                    // Anything older is legitimate re-read/re-run.
                    val returnedSignatures = returnedTools.map { toolCallSignature(it.toolName, it.input) }
                    val lastEmittedSignatures =
                        if (isSmallModelSlot) lastEmittedSmallSignatures else lastEmittedMainSignatures
                    val repeatsExecutedTool = returnedTools.any {
                        it.toolCallId.isNotBlank() &&
                            (it.toolCallId in executedToolCallIds || it.toolCallId in emittedToolCallIds)
                    } || returnedSignatures.any {
                        it in lastExecutedSignatures || it in lastEmittedSignatures
                    } || returnedSignatures.size != returnedSignatures.toSet().size
                    val structurallyInvalidTool = result.message.hasInvalidToolCall(request.tools)
                    val invalidTool = repeatsExecutedTool || structurallyInvalidTool
                    val emptyOut = !result.message.hasMeaningfulOutput()

                    if (invalidTool || emptyOut) {
                        val failureClass = if (invalidTool) FailureClass.INVALID_TOOL_CALL else FailureClass.EMPTY_OUTPUT
                        val classification = classifyRoutingFailure(semanticFailure = failureClass)
                        // A scoped doom-loop repeat is not a route failure:
                        // fail over inside the step, but never ban/cooldown
                        // the route for it.
                        val pureDuplicate = repeatsExecutedTool && !structurallyInvalidTool && !emptyOut
                        if (!pureDuplicate) {
                            inferenceLimiter.recordFailureSignal(route.provider.id, route.credentialId, route.model.id, classification)
                        }
                        if (!pureDuplicate) safeObserve(
                            route,
                            RouteObservation(
                                succeeded = false,
                                durationMs = latencyMs,
                                totalLatencyMs = latencyMs,
                                httpStatus = meta?.httpStatus,
                                responseMetadata = meta,
                                actualModel = meta?.actualModel,
                                failureClass = failureClass,
                                cooldownScope = classification.cooldownScope,
                                mode = TelemetryMode.PROGRAMMING,
                                inputBucket = bucket,
                                emptyOutput = emptyOut && !invalidTool,
                            ),
                        )
                        stepTelemetryLog += OpenCodeStepTelemetry(
                            stepIndex = stepNum,
                            providerId = route.provider.id,
                            modelId = route.model.id,
                            credentialId = route.credentialId,
                            isSmallModel = isSmallModelSlot,
                            switchReason = effectiveSwitchReason,
                            estimatedInputTokens = estimatedInput,
                            reservedOutputTokens = reservedOutput,
                            requiredContextTokens = requiredContext,
                            latencyMs = latencyMs,
                            succeeded = false,
                            failureClass = failureClass,
                        )
                        lastError = IOException(if (invalidTool) "Invalid or repeated tool call" else "Empty response")
                        effectiveSwitchReason = SessionSwitchReason.FAILURE
                        if (!pureDuplicate) recordSessionRouteFailure(route, stepNum)
                        continue
                    }

                    // Step succeeded BEFORE returning to OpenCode: commit active route and emitted tool call IDs.
                    sessionSuccessCount++
                    sessionFailedRoutes.remove(routeKey(route))
                    inferenceLimiter.clearBackoff(route.provider.id, route.credentialId, route.model.id)
                    returnedTools.forEach { tool ->
                        if (tool.toolCallId.isNotBlank()) emittedToolCallIds += tool.toolCallId
                    }
                    // Replace, never accumulate: only this step can doom-loop
                    // the next one. A text-only success clears the slot.
                    if (isSmallModelSlot) {
                        lastEmittedSmallSignatures = returnedSignatures.toSet()
                    } else {
                        lastEmittedMainSignatures = returnedSignatures.toSet()
                    }
                    if (!isSmallModelSlot) {
                        activeMainRef.set(route)
                    }
                    activeRouteRef.set(route)

                    val completionTokens = result.usage?.completionTokens?.takeIf { it > 0 }
                    val tps = measuredTps(completionTokens, latencyMs)
                    safeObserve(
                        route,
                        RouteObservation(
                            succeeded = true,
                            durationMs = latencyMs,
                            meaningfulTtftMs = null,
                            totalLatencyMs = latencyMs,
                            completionTokens = completionTokens,
                            outputTokensPerSecond = tps,
                            httpStatus = meta?.httpStatus,
                            responseMetadata = meta,
                            actualModel = meta?.actualModel,
                            mode = TelemetryMode.PROGRAMMING,
                            inputBucket = bucket,
                        ),
                    )
                    stepTelemetryLog += OpenCodeStepTelemetry(
                        stepIndex = stepNum,
                        providerId = route.provider.id,
                        modelId = route.model.id,
                        credentialId = route.credentialId,
                        isSmallModel = isSmallModelSlot,
                        switchReason = effectiveSwitchReason,
                        estimatedInputTokens = estimatedInput,
                        reservedOutputTokens = reservedOutput,
                        requiredContextTokens = requiredContext,
                        latencyMs = latencyMs,
                        succeeded = true,
                        emittedToolCalls = returnedTools.size,
                        completionTokens = completionTokens,
                    )
                    return@withRealInference result
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    val latencyMs = ((clockNanos() - startedNanos) / 1_000_000L).coerceAtLeast(1L)
                    val httpError = error as? ProviderHttpException
                    val code = routingFailureCode(error)
                    val classification = classifyRoutingFailure(error = error, httpStatus = code)
                    inferenceLimiter.recordFailureSignal(route.provider.id, route.credentialId, route.model.id, classification)
                    if (classification.cooldownScope == CooldownScope.CREDENTIAL) {
                        blockedCredentials += route.credentialId
                    }
                    safeObserve(
                        route,
                        RouteObservation(
                            succeeded = false,
                            durationMs = latencyMs,
                            totalLatencyMs = latencyMs,
                            httpStatus = code,
                            retryAfterMs = httpError?.retryAfterMs,
                            responseMetadata = httpError?.metadata,
                            failureClass = classification.failureClass,
                            cooldownScope = classification.cooldownScope,
                            mode = TelemetryMode.PROGRAMMING,
                            inputBucket = bucket,
                        ),
                    )
                    stepTelemetryLog += OpenCodeStepTelemetry(
                        stepIndex = stepNum,
                        providerId = route.provider.id,
                        modelId = route.model.id,
                        credentialId = route.credentialId,
                        isSmallModel = isSmallModelSlot,
                        switchReason = effectiveSwitchReason,
                        estimatedInputTokens = estimatedInput,
                        reservedOutputTokens = reservedOutput,
                        requiredContextTokens = requiredContext,
                        latencyMs = latencyMs,
                        succeeded = false,
                        failureClass = classification.failureClass,
                    )
                    lastError = error
                    val provenContext = isProvenContextFailure(error, code)
                    val contextSuspect = isContextSuspectFailure(error, code)
                    if (contextSuspect) {
                        // Proven context: floor = failed window. Generic
                        // 400/422: floor = this step's estimated required
                        // context only; the route itself is excluded by
                        // recordSessionRouteFailure below, the session is
                        // not banned to larger windows.
                        val earned = contextFloorForFailure(
                            provenContext,
                            route.model.contextLength,
                            requiredContext,
                        )
                        if (earned > contextFailureFloorTokens) {
                            contextFailureFloorTokens = earned
                            contextFailureFloorBasisTokens = requiredContext
                        }
                    }
                    effectiveSwitchReason = when {
                        provenContext -> SessionSwitchReason.CONTEXT
                        classification.failureClass == FailureClass.RATE_LIMIT ||
                            classification.failureClass == FailureClass.BILLING_OR_CREDITS ->
                            SessionSwitchReason.QUOTA
                        else -> SessionSwitchReason.FAILURE
                    }
                    recordSessionRouteFailure(route, stepNum)
                    if (pinnedNow) {
                        // A deadline expiry must surface as a visible failure, not as
                        // coroutine cancellation swallowed by the gateway.
                        if (error is TimeoutCancellationException) {
                            throw IllegalStateException(
                                "Modelo fixado excedeu o prazo do passo do OpenCode. Nenhum outro modelo foi usado.",
                                error,
                            )
                        }
                        throw error
                    }
                    if (error !is IOException && error !is TimeoutCancellationException && code == null) {
                        throw error
                    }
                }
            }

            throw IllegalStateException(
                "Nenhuma IA gratuita compatível respondeu ao passo do OpenCode. O trabalho foi preservado.",
                lastError,
            )
        }
    }

    private suspend fun safeObserve(route: FreeRoute, observation: RouteObservation) {
        try {
            observe(route, observation)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Telemetry persistence must never fail or replay an OpenCode step.
        }
    }
}
