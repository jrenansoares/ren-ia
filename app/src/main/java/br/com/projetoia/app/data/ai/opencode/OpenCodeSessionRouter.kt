package br.com.projetoia.app.data.ai.opencode

import br.com.projetoia.app.data.ai.CooldownScope
import br.com.projetoia.app.data.ai.FailureClass
import br.com.projetoia.app.data.ai.FreeRoute
import br.com.projetoia.app.data.ai.InferenceActivityLimiter
import br.com.projetoia.app.data.ai.ModelSelectionMode
import br.com.projetoia.app.data.ai.PROGRAMMING_MIN_CONTEXT_TOKENS
import br.com.projetoia.app.data.ai.PROGRAMMING_MIN_OUTPUT_TOKENS
import br.com.projetoia.app.data.ai.ProgrammingRankingRequest
import br.com.projetoia.app.data.ai.RouteBlockReason
import br.com.projetoia.app.data.ai.RouteObservation
import br.com.projetoia.app.data.ai.TelemetryMode
import br.com.projetoia.app.data.ai.classifyRoutingFailure
import br.com.projetoia.app.data.ai.estimateInputTokens
import br.com.projetoia.app.data.ai.evaluateProgrammingRouteBlockReason
import br.com.projetoia.app.data.ai.hasInvalidToolCall
import br.com.projetoia.app.data.ai.hasMeaningfulOutput
import br.com.projetoia.app.data.ai.inputSizeBucketForTokens
import br.com.projetoia.app.data.ai.mergedWithActualModel
import br.com.projetoia.app.data.ai.rankProgrammingRoutes
import br.com.projetoia.app.data.ai.readableFallbackDescription
import br.com.projetoia.app.data.ai.resolvedCredentials
import br.com.projetoia.app.data.ai.routingFailureCode
import br.com.projetoia.app.data.datastore.Settings
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.ai.core.InputSchema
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

internal const val OPENCODE_STEP_FAILOVER_DEADLINE_MS = 120_000L
internal const val OPENCODE_MAX_STEP_ATTEMPTS = 3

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
    val openCodeModels: List<OpenCodeModel>
        get() = (listOf(primary, smallModel) + fallbacks)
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
 * previous tool outputs, and full declared tool JSON schemas. Never logs or stores content.
 */
internal fun estimateOpenCodeStepInputTokens(
    messages: List<UIMessage>,
    tools: List<Tool>,
): Int {
    val baseMessageTokens = estimateInputTokens(messages, toolCount = 0)
    var toolSchemaChars = 0L
    tools.forEach { tool ->
        toolSchemaChars += tool.name.length + tool.description.length + 32L
        val schema = runCatching { tool.parameters() }.getOrNull()
        if (schema is InputSchema.Obj) {
            toolSchemaChars += schema.properties.toString().length
            schema.required?.forEach { toolSchemaChars += it.length + 4L }
        }
    }
    val toolTokens = ((toolSchemaChars + 3L) / 4L) + (tools.size * 24L)
    return (baseMessageTokens.toLong() + toolTokens).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
}

internal fun mapBlockReasonToSwitchReason(reason: RouteBlockReason): SessionSwitchReason = when (reason) {
    RouteBlockReason.INSUFFICIENT_CONTEXT,
    RouteBlockReason.UNKNOWN_CONTEXT_FOR_REQUIREMENT,
    RouteBlockReason.INSUFFICIENT_OUTPUT_TOKENS -> SessionSwitchReason.CONTEXT
    RouteBlockReason.QUOTA_EXHAUSTED,
    RouteBlockReason.ROUTE_IN_COOLDOWN,
    RouteBlockReason.CREDENTIAL_IN_COOLDOWN -> SessionSwitchReason.QUOTA
    else -> SessionSwitchReason.INVALIDATION
}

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
) {
    private val planRef = AtomicReference<OpenCodeSessionPlan?>()
    private val activeMainRef = AtomicReference<FreeRoute?>()
    private val activeRouteRef = AtomicReference<FreeRoute?>()
    private val stepCounter = AtomicInteger(0)
    private val emittedToolCallIds = mutableSetOf<String>()
    private val executedToolCallIds = mutableSetOf<String>()
    private val blockedCredentials = mutableSetOf<String>()
    private val sessionFailedRouteKeys = mutableSetOf<String>()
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
        val plan = planRef.get() ?: initializeSession()
        return inferenceLimiter.withRealInference {
            val settings = settingsProvider()
            val stepNow = now()
            val stepNum = stepCounter.incrementAndGet()

            // Track tool calls already executed by OpenCode in earlier steps.
            request.messages.forEach { message ->
                message.getTools().forEach { tool ->
                    if (tool.output.isNotEmpty() && tool.toolCallId.isNotBlank()) {
                        executedToolCallIds += tool.toolCallId
                    }
                }
            }

            val needsVision = request.messages.any { m ->
                m.parts.any { it is UIMessagePart.Image } ||
                    m.getTools().any { t -> t.output.any { it is UIMessagePart.Image } }
            }
            val estimatedInput = estimateOpenCodeStepInputTokens(request.messages, request.tools)
            val reservedOutput = (request.maxTokens ?: PROGRAMMING_MIN_OUTPUT_TOKENS).coerceIn(512, 8_192)
            val requiredContext = maxOf(PROGRAMMING_MIN_CONTEXT_TOKENS, estimatedInput + reservedOutput)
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
                requiredContextTokens = requiredContext,
                requiredOutputTokens = requiredOutput,
                now = stepNow,
            )

            val anchorRoute = if (isSmallModelSlot) plan.smallModel else (activeMainRef.get() ?: plan.primary)
            val (liveAnchor, anchorBlockReason) = revalidateRoute(settings, anchorRoute, rankingSpec)

            var initialSwitchReason = SessionSwitchReason.NONE
            val stepCandidates = mutableListOf<FreeRoute>()
            if (liveAnchor != null) {
                stepCandidates += liveAnchor
            } else {
                initialSwitchReason = mapBlockReasonToSwitchReason(anchorBlockReason ?: RouteBlockReason.NOT_APPROVED)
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
                    if (stepCandidates.none { routeKey(it) == routeKey(candidate) }) {
                        val (live, _) = revalidateRoute(settings, candidate, rankingSpec)
                        if (live != null) stepCandidates += live
                    }
                }
                // If fixed candidates are exhausted or insufficient (e.g. context grew past all fixed routes),
                // re-rank through ProgrammingRanking — never picking unranked routes.
                if (stepCandidates.isEmpty()) {
                    val reranked = settings.rankProgrammingRoutes(rankingSpec)
                    reranked.routes.forEach { candidate ->
                        if (stepCandidates.none { routeKey(it) == routeKey(candidate) }) {
                            stepCandidates += candidate
                        }
                    }
                }
            }

            if (stepCandidates.isEmpty()) {
                error("Nenhuma API gratuita autorizada compatível para este passo (contexto necessário: $requiredContext tokens).")
            }

            // Execute step with diversified failover strictly BEFORE returning any tool call to OpenCode.
            val triedKeys = mutableSetOf<String>()
            val triedProviders = mutableSetOf<Uuid>()
            val triedCredentials = mutableSetOf<String>()
            var attempts = 0
            var lastError: Throwable? = null
            var effectiveSwitchReason = initialSwitchReason

            while (attempts < maxStepAttempts) {
                val remaining = stepCandidates.filter { candidate ->
                    routeKey(candidate) !in triedKeys && candidate.credentialId !in blockedCredentials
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
                    val result = resolveProvider(route.provider).generateText(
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
                    val latencyMs = ((clockNanos() - startedNanos) / 1_000_000L).coerceAtLeast(1L)
                    val meta = result.metadata.mergedWithActualModel(result.model)
                    val returnedTools = result.message.getTools()
                    val repeatsExecutedTool = returnedTools.any {
                        it.toolCallId.isNotBlank() && it.toolCallId in executedToolCallIds
                    }
                    val invalidTool = repeatsExecutedTool || result.message.hasInvalidToolCall(request.tools)
                    val emptyOut = !result.message.hasMeaningfulOutput()

                    if (invalidTool || emptyOut) {
                        val failureClass = if (invalidTool) FailureClass.INVALID_TOOL_CALL else FailureClass.EMPTY_OUTPUT
                        val classification = classifyRoutingFailure(semanticFailure = failureClass)
                        inferenceLimiter.recordFailureSignal(route.provider.id, route.credentialId, route.model.id, classification)
                        safeObserve(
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
                        sessionFailedRouteKeys += routeKey(route)
                        continue
                    }

                    // Step succeeded BEFORE returning to OpenCode: commit active route and emitted tool call IDs.
                    inferenceLimiter.clearBackoff(route.provider.id, route.credentialId, route.model.id)
                    returnedTools.forEach { tool ->
                        if (tool.toolCallId.isNotBlank()) emittedToolCallIds += tool.toolCallId
                    }
                    if (!isSmallModelSlot) {
                        activeMainRef.set(route)
                    }
                    activeRouteRef.set(route)

                    val completionTokens = result.usage?.completionTokens?.takeIf { it > 0 }
                    val tps = completionTokens?.let { (it * 1_000.0) / latencyMs }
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
                    effectiveSwitchReason = if (classification.failureClass == FailureClass.RATE_LIMIT ||
                        classification.failureClass == FailureClass.BILLING_OR_CREDITS
                    ) {
                        SessionSwitchReason.QUOTA
                    } else {
                        SessionSwitchReason.FAILURE
                    }
                    sessionFailedRouteKeys += routeKey(route)
                    if (pinnedNow || (error !is IOException && code == null)) {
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
