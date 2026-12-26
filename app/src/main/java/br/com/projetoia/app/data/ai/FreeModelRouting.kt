package br.com.projetoia.app.data.ai

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderHttpException
import kotlin.time.TimeSource
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.supportsConversation
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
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
): List<FreeRoute> =
    providers.flatMap { provider ->
        // Every legacy key is its own logical credential with its own
        // check, health, cooldown and consent. No invisible rotation.
        provider.resolvedCredentials().flatMap { credential ->
            provider.models.filter { model ->
                model.id in freeRouter.approvedModelIds && model.id !in freeRouter.excludedModelIds &&
                    isAutomaticRouteCandidate(credential.provider, model) &&
                    hasPassedModelCheck(credential.provider, model) &&
                    catalogAllows(provider, model) && providerReady(provider, now) &&
                    !isCredentialInCooldown(credential.provider, now) &&
                    effectiveRouteCooldownUntil(credential.provider, model) <= now &&
                    (isConfirmedFreeProbe(credential.provider, model) ||
                        hasConsent(credential.provider, model, scope))
            }.map { model ->
                FreeRoute(
                    credential.provider,
                    model,
                    modelCheck(credential.provider, model)?.toolsVerified == true,
                    credential.credentialId,
                )
            }
        }
    }.sortedWith(
        compareBy<FreeRoute> { if (it.model.id == preferredModelId) 0 else 1 }
            .thenBy { providerFallbackPriority(it.provider) }
            .thenByDescending { routeScore(it.model, task) + routeLearningScore(routeHealth(it.provider, it.model)) }
            .thenBy { freeRouter.approvedModelIds.indexOf(it.model.id) }
            .thenBy { it.credentialId },
    )

internal fun routingFailureCode(error: Throwable): Int? =
    (error as? ProviderHttpException)?.statusCode ?: error.cause?.let { routingFailureCode(it) } ?: Regex("(?<![0-9])(401|402|403|404|408|429|500|502|503|504)(?![0-9])")
        .find(error.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()

/** Bounded failover before any streaming output; never replays partially emitted tool calls. */
internal class FreeRoutingProvider(
    private val resolve: (ProviderSetting) -> Provider<ProviderSetting>,
    private val candidates: List<FreeRoute>,
    private val status: MutableStateFlow<String?>,
    private val allowed: (ProviderSetting, Model) -> Boolean = ::isAutomaticRouteCandidate,
    private val observe: suspend (FreeRoute, RouteObservation) -> Unit = { _, _ -> },
    private val mode: TelemetryMode = TelemetryMode.CHAT,
    private val clockNanos: () -> Long = System::nanoTime,
    private val inferenceLimiter: InferenceActivityLimiter? = null,
) : Provider<ProviderSetting> {
    var activeModelId: Uuid? = null
        private set
    private var preferred: FreeRoute? = null
    private val blockedCredentials = mutableSetOf<String>()

    private val cooldownUntil = ConcurrentHashMap<String, Long>()

    override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = candidates.map { it.model }

    private fun routes(params: TextGenerationParams): List<FreeRoute> {
        val now = System.currentTimeMillis()
        return candidates.filter {
            allowed(it.provider, it.model) &&
                (cooldownUntil[cooldownKey(it)] ?: 0) <= now &&
                (params.tools.isEmpty() || ModelAbility.TOOL in it.model.abilities || it.toolsVerified) &&
                it.model.inputModalities.containsAll(params.model.inputModalities) &&
                // Unknown context never satisfies a known minimum requirement.
                (params.model.contextLength == null ||
                    (it.model.contextLength ?: 0) >= (params.model.contextLength ?: 0))
        }.sortedBy { if (it.model.id == preferred?.model?.id) 0 else 1 }.take(6)
    }

    private fun cooldownKey(route: FreeRoute) =
        "${route.provider.id}:${route.model.id}:${route.credentialId}"

    private fun failed(route: FreeRoute, error: Throwable): FailureClassification? {
        if (error is CancellationException) throw error
        val code = routingFailureCode(error)
        if (error !is IOException && code == null) return null
        val classification = classifyRoutingFailure(error = error, httpStatus = code)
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

    private fun select(route: FreeRoute) {
        activeModelId = route.model.id
        preferred = route
        status.value = "Usando ${route.provider.name} · ${route.model.displayName.ifBlank { route.model.modelId }}"
    }

    private fun elapsedMsSince(startNanos: Long): Long =
        ((clockNanos() - startNanos) / 1_000_000L).coerceAtLeast(1L)

    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
        val lease = inferenceLimiter?.beginRealInference()
        return try {
            var last: Throwable? = null
            val bucket = inputSizeBucketForMessages(messages, params.tools.size)
            for (route in routes(params)) {
                if (route.credentialId in blockedCredentials) continue
                select(route)
                val startedNanos = clockNanos()
                try {
                    val result = resolve(route.provider).generateText(route.provider, messages, params.copy(model = requestModel(route), customHeaders = route.model.customHeaders, customBody = route.model.customBodies))
                    val totalMs = elapsedMsSince(startedNanos)
                    val meta = result.metadata.mergedWithActualModel(result.model)
                    if (!result.message.hasMeaningfulOutput()) {
                        val classification = classifyRoutingFailure(semanticFailure = FailureClass.EMPTY_OUTPUT)
                        cooldownUntil[cooldownKey(route)] = System.currentTimeMillis() + classification.cooldownMs
                        inferenceLimiter?.recordFailureSignal(route.provider.id, route.credentialId, route.model.id, classification)
                        report(route, RouteObservation(
                            succeeded = false,
                            durationMs = totalMs,
                            totalLatencyMs = totalMs,
                            httpStatus = meta?.httpStatus,
                            responseMetadata = meta,
                            actualModel = meta?.actualModel,
                            failureClass = FailureClass.EMPTY_OUTPUT,
                            cooldownScope = classification.cooldownScope,
                            mode = mode,
                            inputBucket = bucket,
                            emptyOutput = true,
                        ))
                        last = IOException("Provider returned empty response")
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
                    val classification = classifyRoutingFailure(error = error)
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
            for (route in routes(params)) {
                if (route.credentialId in blockedCredentials) continue
                select(route)
                var emittedUserFacing = false
                var hasMeaningfulOutput = false
                var firstMeaningfulOutputMs: Long? = null
                var firstReasoningMs: Long? = null
                var responseMeta: me.rerere.ai.provider.ProviderResponseMetadata? = null
                var actualModel: String? = null
                var mergedUsage: me.rerere.ai.core.TokenUsage? = null
                var pendingFinish: StreamChunk.Finish? = null
                val startedNanos = clockNanos()
                try {
                    resolve(route.provider).streamText(route.provider, messages, params.copy(model = requestModel(route), customHeaders = route.model.customHeaders, customBody = route.model.customBodies)).collect { chunk ->
                        when (chunk) {
                            is StreamChunk.ResponseMetadata -> {
                                responseMeta = chunk.metadata
                            }
                            is StreamChunk.Usage -> {
                                mergedUsage = if (mergedUsage == null) chunk.usage else me.rerere.ai.core.TokenUsage(
                                    promptTokens = maxOf(mergedUsage!!.promptTokens, chunk.usage.promptTokens),
                                    completionTokens = maxOf(mergedUsage!!.completionTokens, chunk.usage.completionTokens),
                                    totalTokens = maxOf(mergedUsage!!.totalTokens, chunk.usage.totalTokens),
                                    cachedTokens = maxOf(mergedUsage!!.cachedTokens, chunk.usage.cachedTokens),
                                )
                                emit(chunk)
                            }
                            is StreamChunk.Annotations -> {
                                emit(chunk)
                            }
                            is StreamChunk.Finish -> {
                                actualModel = sanitizeObservedModel(chunk.model) ?: actualModel
                                pendingFinish = chunk
                            }
                            is StreamChunk.ReasoningDelta -> {
                                if (chunk.isReasoningContentChunk() && firstReasoningMs == null) {
                                    firstReasoningMs = elapsedMsSince(startedNanos)
                                }
                                emittedUserFacing = true
                                emit(chunk)
                            }
                            else -> {
                                if (chunk.isMeaningfulOutputChunk()) {
                                    hasMeaningfulOutput = true
                                    if (firstMeaningfulOutputMs == null) {
                                        firstMeaningfulOutputMs = elapsedMsSince(startedNanos)
                                    }
                                }
                                if (!chunk.isMetadataOrFramingChunk()) {
                                    emittedUserFacing = true
                                }
                                emit(chunk)
                            }
                        }
                    }
                    val totalMs = elapsedMsSince(startedNanos)
                    val mergedMeta = responseMeta.mergedWithActualModel(actualModel)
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
                        if (!emittedUserFacing) {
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
                    val classification = classifyRoutingFailure(error = error)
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
                    if (emittedUserFacing || failed(route, error) == null) throw error
                    last = error
                }
            }
            throw IllegalStateException("Nenhuma IA gratuita compatível está disponível. O trabalho foi preservado; tente novamente mais tarde.", last)
        } finally {
            if (lease != null) inferenceLimiter.endRealInference(lease)
        }
    }
}
