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
import kotlinx.coroutines.withTimeout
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
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.findModelById
import br.com.projetoia.app.data.datastore.findProvider
import kotlin.uuid.Uuid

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

/** Whether [model] on [provider] satisfies the free-router cost policy (confirmed free or cost-acknowledged). */
internal fun Settings.isCostPolicyAllowed(provider: ProviderSetting, model: Model): Boolean =
    isAutomaticRouteCandidate(provider, model) &&
        (isConfirmedFreeProbe(provider, model) || hasChatConsent(provider, model))

/**
 * Resolves a model for auxiliary/background tasks (titles, suggestions, memory, OCR, translation),
 * enforcing the free-router cost policy whenever [enforceFreePolicy] is true (A16-R04).
 */
internal fun Settings.resolveAuxiliaryRoute(
    preferredModelId: Uuid?,
    enforceFreePolicy: Boolean = freeRouter.enabled,
    requireTools: Boolean = false,
    requireVision: Boolean = false,
): Pair<ProviderSetting, Model>? {
    val preferredModel = preferredModelId?.let { findModelById(it) }
    val preferredProvider = preferredModel?.findProvider(providers)
    if (preferredModel != null && preferredProvider != null) {
        if (!enforceFreePolicy) {
            // Even a manually configured auxiliary model executes through
            // one explicit credential copy, never the multi-key field.
            return explicitProviderCopy(preferredProvider, preferredModel) to preferredModel
        }
        // Consent and tool verification belong to one exact credential:
        // "some key is consented" must never execute through another key.
        val credential = preferredProvider.resolvedCredentials().firstOrNull { candidate ->
            isCostPolicyAllowed(candidate.provider, preferredModel) &&
                (!requireTools || ModelAbility.TOOL in preferredModel.abilities ||
                    modelCheck(candidate.provider, preferredModel)?.toolsVerified == true) &&
                (!requireVision || Modality.IMAGE in preferredModel.inputModalities)
        }
        if (credential != null) return credential.provider to preferredModel
    }
    val fallback = automaticRoutes(task = "", preferredModelId = preferredModelId).firstOrNull { route ->
        (!requireTools || ModelAbility.TOOL in route.model.abilities || route.toolsVerified) &&
            (!requireVision || Modality.IMAGE in route.model.inputModalities)
    } ?: return null
    return fallback.provider to fallback.model
}

/**
 * One explicit credential copy for manual/pinned execution: prefer a
 * credential consented and verified for [scope], then a consented one,
 * then the first configured credential. The multi-key field itself is
 * never handed to a provider client.
 */
internal fun Settings.explicitProviderCopy(
    provider: ProviderSetting,
    model: Model,
    scope: ConsentScope = ConsentScope.CHAT,
): ProviderSetting {
    val credentials = provider.resolvedCredentials()
    return (credentials.firstOrNull {
        hasConsent(it.provider, model, scope) && hasPassedModelCheck(it.provider, model)
    } ?: credentials.firstOrNull {
        hasConsent(it.provider, model, scope)
    } ?: credentials.firstOrNull())?.provider ?: provider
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
                preferredModelId = preferredModelId,
                selectionMode = mode,
                isNewConversation = false,
                now = now,
                explorationRoll = 1.0,
            ),
        ).routes
    }
    return evaluateAutomaticRoutes(
        RouteHardFilterSpec(
            scope = scope,
            now = now,
        ),
    ).eligible.sortedWith(
        compareBy<FreeRoute> { if (it.model.id == preferredModelId) 0 else 1 }
            .thenBy { providerFallbackPriority(it.provider) }
            .thenByDescending { routeScore(it.model, task) + routeLearningScore(routeHealth(it.provider, it.model)) }
            .thenBy { freeRouter.approvedModelIds.indexOf(it.model.id) }
            .thenBy { it.credentialId },
    )
}

internal fun routingFailureCode(error: Throwable): Int? =
    (error as? ProviderHttpException)?.statusCode ?: error.cause?.let { routingFailureCode(it) } ?: Regex("(?<![0-9])(401|402|403|404|408|429|500|502|503|504)(?![0-9])")
        .find(error.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()

internal const val FAILOVER_TOTAL_DEADLINE_MS = 10_000L
internal const val MAX_FAILOVER_ATTEMPTS = 3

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

private class PreCommitFailoverTimeoutException : IOException("Failover pre-commit deadline exceeded")
private class InvalidToolCallFailoverException : IOException("Provider returned invalid tool call")

private class StreamToolCallAccumulator(
    val id: String,
    val name: StringBuilder = StringBuilder(),
    val input: StringBuilder = StringBuilder(),
)

/**
 * Bounded failover before any committed output:
 * - Total failover deadline of 10s (before first committed meaningful output).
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
    private val totalFailoverDeadlineMs: Long = FAILOVER_TOTAL_DEADLINE_MS,
    private val maxFailoverAttempts: Int = MAX_FAILOVER_ATTEMPTS,
    private val statusFormatter: (FreeRoute, AutoSelectionReason) -> String = ::defaultAutoRouteStatus,
) : Provider<ProviderSetting> {
    var activeModelId: Uuid? = null
        private set
    var activeSelectionReason: AutoSelectionReason? = null
        private set
    private var preferred: FreeRoute? = null
    private val blockedCredentials = mutableSetOf<String>()

    private val cooldownUntil = ConcurrentHashMap<String, Long>()

    override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = candidates.map { it.model }

    private fun eligiblePool(params: TextGenerationParams): List<FreeRoute> {
        val now = System.currentTimeMillis()
        return candidates.filter {
            allowed(it.provider, it.model) &&
                it.credentialId !in blockedCredentials &&
                (cooldownUntil[cooldownKey(it)] ?: 0) <= now &&
                (params.tools.isEmpty() || ModelAbility.TOOL in it.model.abilities || it.toolsVerified) &&
                it.model.inputModalities.containsAll(params.model.inputModalities) &&
                // Unknown context never satisfies a known minimum requirement.
                (params.model.contextLength == null ||
                    (it.model.contextLength ?: 0) >= (params.model.contextLength ?: 0))
        }.sortedBy { if (it.model.id == preferred?.model?.id && it.credentialId == preferred?.credentialId) 0 else 1 }
    }

    private fun nextDiversifiedCandidate(
        pool: List<FreeRoute>,
        triedKeys: Set<String>,
        triedProviders: Set<Uuid>,
        triedCredentials: Set<String>,
    ): FreeRoute? {
        val remaining = pool.filter { route ->
            cooldownKey(route) !in triedKeys && route.credentialId !in blockedCredentials
        }
        if (remaining.isEmpty()) return null
        if (triedKeys.isEmpty()) return remaining.first()
        // Diversify across providers first, then distinct credentials, then remaining models.
        return remaining.firstOrNull { it.provider.id !in triedProviders && it.credentialId !in triedCredentials }
            ?: remaining.firstOrNull { it.credentialId !in triedCredentials }
            ?: remaining.first()
    }

    private fun cooldownKey(route: FreeRoute) =
        "${route.provider.id}:${route.model.id}:${route.credentialId}"

    private fun failed(route: FreeRoute, error: Throwable): FailureClassification? {
        if (error is CancellationException && error !is TimeoutCancellationException) throw error
        val code = routingFailureCode(error)
        val isTimeout = error is TimeoutCancellationException || error is PreCommitFailoverTimeoutException
        if (error !is IOException && code == null && !isTimeout) return null
        val classification = classifyRoutingFailure(
            error = error,
            httpStatus = code,
            semanticFailure = if (error is PreCommitFailoverTimeoutException) FailureClass.TIMEOUT else null,
        )
        cooldownUntil[cooldownKey(route)] = System.currentTimeMillis() + classification.cooldownMs
        inferenceLimiter?.recordFailureSignal(route.provider.id, route.credentialId, route.model.id, classification)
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
        val reason = if (isFallbackAttempt) {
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
        return totalFailoverDeadlineMs - elapsed
    }

    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
        val lease = inferenceLimiter?.beginRealInference()
        return try {
            var last: Throwable? = null
            val bucket = inputSizeBucketForMessages(messages, params.tools.size)
            val failoverStartNanos = clockNanos()
            val pool = eligiblePool(params)
            val triedKeys = mutableSetOf<String>()
            val triedProviders = mutableSetOf<Uuid>()
            val triedCredentials = mutableSetOf<String>()
            var attempts = 0

            while (attempts < maxFailoverAttempts) {
                val remainingMs = remainingDeadlineMs(failoverStartNanos)
                if (remainingMs <= 0L) {
                    if (last == null) last = PreCommitFailoverTimeoutException()
                    break
                }
                val route = nextDiversifiedCandidate(pool, triedKeys, triedProviders, triedCredentials) ?: break
                triedKeys += cooldownKey(route)
                triedProviders += route.provider.id
                triedCredentials += route.credentialId
                attempts++

                select(route, isFallbackAttempt = attempts > 1)
                val startedNanos = clockNanos()
                try {
                    val result = withTimeout(remainingMs) {
                        resolve(route.provider).generateText(
                            route.provider,
                            messages,
                            params.copy(model = requestModel(route), customHeaders = route.model.customHeaders, customBody = route.model.customBodies),
                        )
                    }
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
                        last = if (invalidTool) InvalidToolCallFailoverException() else IOException("Provider returned empty response")
                        continue
                    }
                    inferenceLimiter?.clearBackoff(route.provider.id, route.credentialId, route.model.id)
                    val completionTokens = result.usage?.completionTokens?.takeIf { it > 0 }
                    val tps = completionTokens?.let { (it * 1_000.0) / totalMs }
                    report(route, RouteObservation(
                        succeeded = true,
                        durationMs = totalMs,
                        meaningfulTtftMs = null,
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
                        semanticFailure = if (error is TimeoutCancellationException) FailureClass.TIMEOUT else null,
                    )
                    report(route, RouteObservation(
                        succeeded = false,
                        durationMs = totalMs,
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
                    last = error
                }
            }
            throw IllegalStateException("Nenhuma IA gratuita compatível está disponível. O trabalho foi preservado; tente novamente mais tarde.", last)
        } finally {
            if (lease != null) inferenceLimiter.endRealInference(lease)
        }
    }

    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
        val lease = inferenceLimiter?.beginRealInference()
        try {
            var last: Throwable? = null
            val bucket = inputSizeBucketForMessages(messages, params.tools.size)
            val failoverStartNanos = clockNanos()
            val pool = eligiblePool(params)
            val triedKeys = mutableSetOf<String>()
            val triedProviders = mutableSetOf<Uuid>()
            val triedCredentials = mutableSetOf<String>()
            var attempts = 0

            while (attempts < maxFailoverAttempts) {
                val initialRemainingMs = remainingDeadlineMs(failoverStartNanos)
                if (initialRemainingMs <= 0L) {
                    if (last == null) last = PreCommitFailoverTimeoutException()
                    break
                }
                val route = nextDiversifiedCandidate(pool, triedKeys, triedProviders, triedCredentials) ?: break
                triedKeys += cooldownKey(route)
                triedProviders += route.provider.id
                triedCredentials += route.credentialId
                attempts++

                select(route, isFallbackAttempt = attempts > 1)
                var committed = false
                var hasMeaningfulOutput = false
                var firstMeaningfulOutputMs: Long? = null
                var firstReasoningMs: Long? = null
                var responseMeta: me.rerere.ai.provider.ProviderResponseMetadata? = null
                var actualModel: String? = null
                var mergedUsage: me.rerere.ai.core.TokenUsage? = null
                var pendingFinish: StreamChunk.Finish? = null
                val preCommitBuffer = mutableListOf<StreamChunk>()
                val toolCallBuffers = linkedMapOf<String, StreamToolCallAccumulator>()
                val startedNanos = clockNanos()

                var preCommitTimedOut = false
                var activeWatchdog: kotlinx.coroutines.Job? = null
                suspend fun flushAndCommit(triggerChunk: StreamChunk? = null) {
                    if (!committed) {
                        committed = true
                        activeWatchdog?.cancel()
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
                    try {
                        coroutineScope {
                            val scopeJob = coroutineContext.job
                            val watchdog = launch(start = CoroutineStart.UNDISPATCHED) {
                                val remaining = remainingDeadlineMs(failoverStartNanos)
                                if (remaining > 0L) delay(remaining)
                                if (!committed) {
                                    preCommitTimedOut = true
                                    scopeJob.cancel(CancellationException("Failover pre-commit deadline exceeded"))
                                }
                            }
                            activeWatchdog = watchdog
                            try {
                                upstream.collect { chunk ->
                                    if (!committed && remainingDeadlineMs(failoverStartNanos) <= 0L) {
                                        preCommitTimedOut = true
                                        throw PreCommitFailoverTimeoutException()
                                    }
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
                                            if (committed) emit(chunk) else preCommitBuffer += chunk
                                        }
                                        is StreamChunk.Finish -> {
                                            actualModel = sanitizeObservedModel(chunk.model) ?: actualModel
                                            pendingFinish = chunk
                                        }
                                        is StreamChunk.ReasoningDelta -> {
                                            if (chunk.isReasoningContentChunk() && firstReasoningMs == null) {
                                                firstReasoningMs = elapsedMsSince(startedNanos)
                                            }
                                            if (committed) emit(chunk) else preCommitBuffer += chunk
                                        }
                                        is StreamChunk.ToolCallStart -> {
                                            val acc = toolCallBuffers.getOrPut(chunk.id) { StreamToolCallAccumulator(chunk.id) }
                                            if (chunk.toolName.isNotEmpty()) acc.name.append(chunk.toolName)
                                            if (committed) {
                                                emit(chunk)
                                            } else if (params.tools.isEmpty() && chunk.toolName.isNotBlank()) {
                                                hasMeaningfulOutput = true
                                                if (firstMeaningfulOutputMs == null) {
                                                    firstMeaningfulOutputMs = elapsedMsSince(startedNanos)
                                                }
                                                flushAndCommit(chunk)
                                            } else {
                                                preCommitBuffer += chunk
                                            }
                                        }
                                        is StreamChunk.ToolCallDelta -> {
                                            val acc = toolCallBuffers.getOrPut(chunk.id) { StreamToolCallAccumulator(chunk.id) }
                                            if (chunk.toolNameDelta.isNotEmpty()) acc.name.append(chunk.toolNameDelta)
                                            if (chunk.inputDelta.isNotEmpty()) acc.input.append(chunk.inputDelta)
                                            if (committed) emit(chunk) else preCommitBuffer += chunk
                                        }
                                        is StreamChunk.ToolCallEnd -> {
                                            val acc = toolCallBuffers[chunk.id]
                                            if (committed) {
                                                emit(chunk)
                                            } else if (params.tools.isNotEmpty() && acc != null) {
                                                preCommitBuffer += chunk
                                                if (!isValidToolCall(acc.name.toString(), acc.input.toString(), params.tools)) {
                                                    throw InvalidToolCallFailoverException()
                                                }
                                                hasMeaningfulOutput = true
                                                if (firstMeaningfulOutputMs == null) {
                                                    firstMeaningfulOutputMs = elapsedMsSince(startedNanos)
                                                }
                                                flushAndCommit()
                                            } else {
                                                preCommitBuffer += chunk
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
                                                if (committed) emit(chunk) else preCommitBuffer += chunk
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
                        if (preCommitTimedOut && !committed) {
                            throw PreCommitFailoverTimeoutException()
                        }
                        throw cancelled
                    }

                    val totalMs = elapsedMsSince(startedNanos)
                    val mergedMeta = responseMeta.mergedWithActualModel(actualModel)
                    val hasInvalidToolCall = toolCallBuffers.values.any { acc ->
                        !isValidToolCall(acc.name.toString(), acc.input.toString(), params.tools)
                    }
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
                        if (!committed) {
                            preCommitBuffer.clear()
                            last = InvalidToolCallFailoverException()
                            continue
                        }
                        pendingFinish?.let { emit(it) }
                        return@flow
                    }

                    // Flush valid tool calls that ended at stream close without an explicit ToolCallEnd.
                    if (!committed && toolCallBuffers.isNotEmpty()) {
                        hasMeaningfulOutput = true
                        if (firstMeaningfulOutputMs == null) {
                            firstMeaningfulOutputMs = totalMs
                        }
                        flushAndCommit()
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
                        if (!committed) {
                            preCommitBuffer.clear()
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
                    val tps = completionTokens?.let { (it * 1_000.0) / genWindowMs }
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
                        is PreCommitFailoverTimeoutException, is TimeoutCancellationException -> FailureClass.TIMEOUT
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
                    if (committed) throw error
                    preCommitBuffer.clear()
                    if (failed(route, error) == null) throw error
                    last = error
                }
            }
            throw IllegalStateException("Nenhuma IA gratuita compatível está disponível. O trabalho foi preservado; tente novamente mais tarde.", last)
        } finally {
            if (lease != null) inferenceLimiter.endRealInference(lease)
        }
    }
}
