package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.Settings
import java.util.Locale
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import kotlin.math.max
import kotlin.random.Random
import kotlin.uuid.Uuid

internal const val CHAT_EXPLORATION_RATE = 0.05
internal const val CHAT_COMPLEX_QUALITY_FLOOR = 70
internal const val CHAT_MODERATE_QUALITY_FLOOR = 55
internal const val CHAT_SIMPLE_QUALITY_FLOOR = 35

internal const val CONVERSATION_HYSTERESIS_BONUS = 4.5
internal const val CONVERSATION_AFFINITY_WINDOW_MS = 30 * 60_000L
internal const val USER_PREFERENCE_BONUS = 12.0

/**
 * Cold-start TTFT estimate for a route with no measurement yet. It is a
 * prediction, not a measurement: ranking confidence/labels keep using
 * ttftMeasured, but the failover budget must use this estimate instead of
 * treating an unmeasured healthy leader as instant (budget floor 3s).
 */
internal const val COLD_START_GENERAL_TTFT_MS = 2_200.0
private const val COLD_START_COMPACT_TTFT_MS = 1_700.0
private const val UNKNOWN_QUOTA_WINDOW_FALLBACK_MS = 60_000L

/** Complexity tier for chat routing quality floors and score weighting. */
@Serializable
enum class ChatRequestComplexity {
    SIMPLE,
    MODERATE,
    COMPLEX,
}

/** Short structured reason explaining why automatic routing chose a route. */
@Serializable
enum class AutoSelectionReason {
    FASTEST_MEASURED,
    BEST_FOR_COMPLEX,
    CONVERSATION_CONTINUITY,
    USER_PREFERRED,
    EXPLORATION,
    FALLBACK_AFTER_FAILURE,
    MANUAL_FALLBACK,
    BEST_AVAILABLE,
    UNKNOWN_CONTEXT_LAST_RESORT,
}

internal fun AutoSelectionReason.shortFallbackLabel(predictedTtftP75Ms: Double? = null): String = when (this) {
    AutoSelectionReason.FASTEST_MEASURED -> {
        val ms = predictedTtftP75Ms?.toLong()?.takeIf { it > 0L }
        if (ms != null) "Mais rápido (~${ms} ms)" else "Mais rápido"
    }
    AutoSelectionReason.BEST_FOR_COMPLEX -> "Mais capaz para tarefa complexa"
    AutoSelectionReason.CONVERSATION_CONTINUITY -> "Mantido nesta conversa"
    AutoSelectionReason.USER_PREFERRED -> "Modelo preferido disponível"
    AutoSelectionReason.EXPLORATION -> "Teste rápido de alternativa"
    AutoSelectionReason.FALLBACK_AFTER_FAILURE -> "Alternativa após falha anterior"
    AutoSelectionReason.MANUAL_FALLBACK -> "Automático esgotou; usando seu modelo manual"
    AutoSelectionReason.BEST_AVAILABLE -> "Melhor rota disponível"
    AutoSelectionReason.UNKNOWN_CONTEXT_LAST_RESORT -> "Contexto desconhecido — única rota disponível"
}

internal fun ChatRequestComplexity.qualityFloor(): Int = when (this) {
    ChatRequestComplexity.SIMPLE -> CHAT_SIMPLE_QUALITY_FLOOR
    ChatRequestComplexity.MODERATE -> CHAT_MODERATE_QUALITY_FLOOR
    ChatRequestComplexity.COMPLEX -> CHAT_COMPLEX_QUALITY_FLOOR
}

private val COMPLEX_PROMPT_KEYWORDS = listOf(
    "arquitetura", "architecture", "refator", "refactor", "debug", "depur",
    "algoritmo", "algorithm", "prova matemática", "mathematical proof", "teorema",
    "theorem", "otimiz", "optimi", "concorrência", "concurrency", "deadlock",
    "vulnerabilidade", "vulnerability", "segurança", "security audit",
    "sistema distribuído", "distributed system", "compilador", "compiler",
    "análise profunda", "deep analysis", "plano detalhado", "detailed plan",
    "compare detalhadamente", "trade-off", "tradeoff", "stacktrace", "stack trace",
    "migração", "migration", "escreva o código", "write code", "implemente",
    "implement", "corrija o bug", "fix the bug", "sql query", "regex",
)

private val MODERATE_PROMPT_KEYWORDS = listOf(
    "explique", "explain", "resuma", "summarize", "analise", "análise", "analyze",
    "planej", "plan", "compare", "comparar", "código", "codigo", "code", "program",
    "script", "função", "function", "bug", "erro", "error", "matem", "calcul",
    "traduza", "translate", "revise", "review", "redija", "escreva um texto",
)

/**
 * Deterministic complexity classifier using only prompt structure and coarse length signals.
 * Never persists or logs prompt content.
 *
 * Complexity looks at the turn in context, not only the last message: a
 * short follow-up ("continua", "e depois?") after a complex exchange stays
 * complex instead of dropping to SIMPLE (and becoming exploration-eligible).
 * Only the most recent messages count, bounded per message.
 */
internal fun classifyChatRequestComplexity(
    task: String,
    inputBucket: InputSizeBucket = InputSizeBucket.SHORT,
    requireTools: Boolean = false,
    contextMessages: List<UIMessage> = emptyList(),
): ChatRequestComplexity {
    val trimmed = task.trim()
    // Recent user turns only: assistant verbosity must not raise the floor.
    val contextText = contextMessages
        .filter { it.role == me.rerere.ai.core.MessageRole.USER }
        .takeLast(4)
        .joinToString(separator = "\n") { it.toText().take(2_000) }
    val lower = (trimmed + "\n" + contextText).lowercase(Locale.ROOT)
    val hasCodeFence = "```" in trimmed || "```" in contextText
    val hasComplexKeyword = COMPLEX_PROMPT_KEYWORDS.any { it in lower }
    val hasModerateKeyword = MODERATE_PROMPT_KEYWORDS.any { it in lower }
    val lineCount = trimmed.count { it == '\n' } + 1

    if (inputBucket == InputSizeBucket.LONG || hasCodeFence || hasComplexKeyword || lineCount >= 12) {
        return ChatRequestComplexity.COMPLEX
    }
    if (requireTools || inputBucket == InputSizeBucket.MEDIUM || hasModerateKeyword || trimmed.length >= 280) {
        return ChatRequestComplexity.MODERATE
    }
    return ChatRequestComplexity.SIMPLE
}

internal data class ChatRankingRequest(
    val task: String = "",
    val messages: List<UIMessage> = emptyList(),
    val inputBucket: InputSizeBucket? = null,
    val complexityOverride: ChatRequestComplexity? = null,
    val preferredModelId: Uuid? = null,
    val selectionMode: ModelSelectionMode = ModelSelectionMode.AUTO,
    val lastConversationModelId: Uuid? = null,
    val lastConversationCredentialId: String? = null,
    val isNewConversation: Boolean = false,
    val requireVision: Boolean = false,
    val requireTools: Boolean = false,
    val minContextTokens: Int? = null,
    val now: Long = System.currentTimeMillis(),
    /** Injectable uniform roll in [0.0, 1.0) for deterministic exploration tests. */
    val explorationRoll: Double = Random.Default.nextDouble(),
    /**
     * Tier-3 unknown-context last resort. Chat keeps it (labelled);
     * compression opts out so a long history is never sent to a route
     * whose window nobody has proven.
     */
    val allowUnknownContextLastResort: Boolean = true,
)

internal data class ChatScoreBreakdown(
    val predictedTtftP75Ms: Double,
    val ttftMeasured: Boolean,
    val ttftScore: Double,
    val reliability: Double,
    val reliabilityScore: Double,
    val qualityPrior: QualityPrior,
    val qualityScore: Double,
    val quotaPressurePenalty: Double,
    val uncertainty: Double,
    val uncertaintyPenalty: Double,
    val hysteresisBonus: Double,
    val preferenceBonus: Double,
    val meetsQualityFloor: Boolean,
    val totalScore: Double,
)

internal data class RankedChatRoute(
    val route: FreeRoute,
    val breakdown: ChatScoreBreakdown,
    val reason: AutoSelectionReason,
)

internal data class ChatRankingDecision(
    val complexity: ChatRequestComplexity,
    val qualityFloor: Int,
    val inputBucket: InputSizeBucket,
    val ranked: List<RankedChatRoute>,
    val blocked: List<BlockedRoute>,
    val explorationApplied: Boolean,
) {
    val selected: RankedChatRoute? get() = ranked.firstOrNull()
    val routes: List<FreeRoute>
        get() = ranked.map { entry ->
            entry.route.copy(
                selectionReason = entry.reason,
                // Always carry the prediction: measured p75 when available,
                // otherwise the cold-start estimate, so the per-attempt
                // failover budget never treats an unmeasured route as 0ms.
                predictedTtftP75Ms = entry.breakdown.predictedTtftP75Ms,
                meetsQualityFloor = entry.breakdown.meetsQualityFloor,
            )
        }
}

private fun bucketScaleFactor(from: InputSizeBucket, to: InputSizeBucket): Double {
    if (from == to) return 1.0
    return when (from to to) {
        InputSizeBucket.SHORT to InputSizeBucket.MEDIUM -> 1.15
        InputSizeBucket.SHORT to InputSizeBucket.LONG -> 1.35
        InputSizeBucket.MEDIUM to InputSizeBucket.LONG -> 1.20
        InputSizeBucket.MEDIUM to InputSizeBucket.SHORT -> 0.90
        InputSizeBucket.LONG to InputSizeBucket.MEDIUM -> 0.88
        InputSizeBucket.LONG to InputSizeBucket.SHORT -> 0.80
        else -> 1.0
    }
}

private fun Settings.predictTtftP75Ms(
    provider: ProviderSetting,
    model: Model,
    inputBucket: InputSizeBucket,
    prior: QualityPrior,
    now: Long,
): Pair<Double, Boolean> {
    val exact = routeTelemetry(provider, model, TelemetryMode.CHAT, inputBucket)
    val exactP75 = exact?.estimatedTtftP75Ms(now)
    if (exactP75 != null) return exactP75 to true

    val sameMode = routeTelemetryForMode(provider, model, TelemetryMode.CHAT)
    var weightedSum = 0.0
    var weightSum = 0.0
    sameMode.forEach { stats ->
        val decayed = stats.decayedAt(now)
        val p75 = decayed.estimatedTtftP75Ms(now) ?: return@forEach
        val weight = decayed.ttftWeight
        if (weight > 1e-6) {
            weightedSum += p75 * bucketScaleFactor(stats.inputBucket, inputBucket) * weight
            weightSum += weight
        }
    }
    if (weightSum > 1e-6) return (weightedSum / weightSum) to true

    val coldEstimate = if (prior.chatScore <= 58) COLD_START_COMPACT_TTFT_MS else COLD_START_GENERAL_TTFT_MS
    return coldEstimate to false
}

private fun Settings.aggregateChatTelemetry(
    provider: ProviderSetting,
    model: Model,
    inputBucket: InputSizeBucket,
    now: Long,
): Triple<Double, Double, Double> {
    // Returns (reliability, effectiveSampleWeight, semanticFailurePenalty)
    val allStats = routeTelemetryForMode(provider, model, TelemetryMode.CHAT).map { it.decayedAt(now) }
    var weightedSuccesses = 0.0
    var weightedFailures = 0.0
    var weightedSemanticFailures = 0.0
    var totalTtftWeight = 0.0
    allStats.forEach { stats ->
        val bucketWeight = if (stats.inputBucket == inputBucket) 1.0 else 0.5
        weightedSuccesses += stats.decayedSuccesses * bucketWeight
        weightedFailures += stats.decayedFailures * bucketWeight
        weightedSemanticFailures += (stats.decayedEmptyFailures + stats.decayedToolFailures) * bucketWeight
        totalTtftWeight += stats.ttftWeight * bucketWeight
    }
    val reliability = (weightedSuccesses + 2.0) / (weightedSuccesses + weightedFailures + 3.0)
    val totalObs = weightedSuccesses + weightedFailures
    val semanticRate = if (totalObs > 1e-6) (weightedSemanticFailures / totalObs).coerceIn(0.0, 1.0) else 0.0
    val sampleWeight = totalTtftWeight + 0.5 * totalObs
    return Triple(reliability, sampleWeight, semanticRate)
}

internal fun Settings.computeQuotaPressurePenalty(
    provider: ProviderSetting,
    model: Model,
    now: Long = System.currentTimeMillis(),
): Double {
    val states = listOfNotNull(routeQuotaState(provider, model), credentialQuotaState(provider))
    var maxPenalty = 0.0
    states.forEach { state ->
        val reqActive = state.resetRequestsAtMs?.let { it > now }
            ?: (state.updatedAt > 0L && now - state.updatedAt < UNKNOWN_QUOTA_WINDOW_FALLBACK_MS)
        if (reqActive && state.remainingRequests != null) {
            val rem = state.remainingRequests
            val lim = state.limitRequests
            val penalty = when {
                rem <= 0L -> 18.0
                rem <= 2L -> 12.0 + (3L - rem) * 2.0
                lim != null && lim > 0L -> {
                    val ratio = rem.toDouble() / lim.toDouble()
                    if (ratio < 0.25) ((0.25 - ratio) / 0.25) * 14.0 else 0.0
                }
                else -> 0.0
            }
            maxPenalty = max(maxPenalty, penalty)
        }
        val tokActive = state.resetTokensAtMs?.let { it > now }
            ?: (state.updatedAt > 0L && now - state.updatedAt < UNKNOWN_QUOTA_WINDOW_FALLBACK_MS)
        if (tokActive && state.remainingTokens != null && state.limitTokens != null && state.limitTokens > 0L) {
            val ratio = state.remainingTokens.toDouble() / state.limitTokens.toDouble()
            if (ratio < 0.25) {
                val penalty = ((0.25 - ratio) / 0.25) * 14.0
                maxPenalty = max(maxPenalty, penalty)
            }
        }
    }
    return maxPenalty.coerceIn(0.0, 18.0)
}

/**
 * Ranks eligible chat routes using predicted TTFT p75, reliability, versioned quality prior
 * (with user overrides), quota pressure, uncertainty, complexity quality floors, per-conversation
 * hysteresis, preference bonus, and bounded 5% exploration on new simple conversations only.
 */
internal fun Settings.rankChatRoutes(request: ChatRankingRequest = ChatRankingRequest()): ChatRankingDecision {
    val bucket = request.inputBucket ?: when {
        request.messages.isNotEmpty() -> inputSizeBucketForMessages(request.messages, if (request.requireTools) 1 else 0)
        request.task.isNotEmpty() -> inputSizeBucketForTokens(((request.task.length + 3) / 4).coerceAtLeast(1))
        else -> InputSizeBucket.SHORT
    }
    val complexity = request.complexityOverride ?: classifyChatRequestComplexity(
        task = request.task,
        inputBucket = bucket,
        requireTools = request.requireTools,
        contextMessages = request.messages,
    )
    val floor = complexity.qualityFloor()
    val pinnedId = if (request.selectionMode == ModelSelectionMode.PINNED) request.preferredModelId else null

    val baseEligibility = evaluateAutomaticRoutes(
        RouteHardFilterSpec(
            scope = ConsentScope.CHAT,
            requireVision = request.requireVision,
            requireTools = request.requireTools,
            minContextTokens = request.minContextTokens,
            pinnedModelId = pinnedId,
            now = request.now,
        ),
    )

    // Pool empty only because every otherwise-eligible route has an
    // unknown/prior-only window above the small-request floor: run the best
    // such route as a visibly-labelled last resort (tier 3) instead of
    // returning an empty pool that dies before the starter fallback.
    val eligibility = if (request.allowUnknownContextLastResort &&
        baseEligibility.eligible.isEmpty() && request.minContextTokens != null &&
        request.minContextTokens > UNKNOWN_CONTEXT_SMALL_REQUEST_MAX_TOKENS
    ) {
        val unknownBlocked = baseEligibility.blocked
            .filter { it.reason == RouteBlockReason.UNKNOWN_CONTEXT_FOR_REQUIREMENT }
            .map { Triple(it.provider.id, it.model.id, it.credentialId) }.toSet()
        val withoutContext = evaluateAutomaticRoutes(
            RouteHardFilterSpec(
                scope = ConsentScope.CHAT,
                requireVision = request.requireVision,
                requireTools = request.requireTools,
                minContextTokens = null,
                pinnedModelId = pinnedId,
                now = request.now,
            ),
        )
        val lastResort = withoutContext.eligible
            .filter { Triple(it.provider.id, it.model.id, it.credentialId) in unknownBlocked }
            .map { it.copy(contextTier = 3) }
        if (lastResort.isEmpty()) {
            baseEligibility
        } else {
            RouteEligibilityReport(
                eligible = lastResort,
                blocked = baseEligibility.blocked.filterNot {
                    Triple(it.provider.id, it.model.id, it.credentialId) in unknownBlocked
                },
            )
        }
    } else {
        baseEligibility
    }

    if (eligibility.eligible.isEmpty()) {
        return ChatRankingDecision(
            complexity = complexity,
            qualityFloor = floor,
            inputBucket = bucket,
            ranked = emptyList(),
            blocked = eligibility.blocked,
            explorationApplied = false,
        )
    }

    val qualityWeight = when (complexity) {
        ChatRequestComplexity.SIMPLE -> 0.10
        ChatRequestComplexity.MODERATE -> 0.25
        ChatRequestComplexity.COMPLEX -> 0.45
    }

    val scored = eligibility.eligible.map { route ->
        val prior = effectiveQualityPrior(route.provider, route.model)
        val (predictedTtft, ttftMeasured) = predictTtftP75Ms(route.provider, route.model, bucket, prior, request.now)
        val ttftScore = 45.0 / (1.0 + (predictedTtft / 1_500.0))

        val (reliability, sampleWeight, semanticFailureRate) = aggregateChatTelemetry(
            route.provider,
            route.model,
            bucket,
            request.now,
        )
        val consecutiveFailures = routeHealth(route.provider, route.model)?.consecutiveFailures ?: 0
        val reliabilityScore = (reliability * 25.0) -
            (consecutiveFailures * 3.0).coerceAtMost(12.0) -
            (semanticFailureRate * 8.0)

        val qualityScore = prior.chatScore * qualityWeight
        val quotaPenalty = computeQuotaPressurePenalty(route.provider, route.model, request.now)
        val uncertainty = 1.0 / (1.0 + sampleWeight)
        val uncertaintyPenalty = uncertainty * 6.0

        val meetsFloor = prior.chatScore >= floor
        val isConversationRoute = !request.isNewConversation &&
            request.lastConversationModelId != null &&
            route.model.id == request.lastConversationModelId &&
            (request.lastConversationCredentialId == null || route.credentialId == request.lastConversationCredentialId)
        val hysteresisBonus = if (isConversationRoute && meetsFloor && quotaPenalty < 6.0 && consecutiveFailures == 0) {
            CONVERSATION_HYSTERESIS_BONUS
        } else {
            0.0
        }

        val isPreferred = request.selectionMode == ModelSelectionMode.PREFERRED &&
            request.preferredModelId != null &&
            route.model.id == request.preferredModelId
        val preferenceBonus = if (isPreferred && quotaPenalty < 10.0) USER_PREFERENCE_BONUS else 0.0

        val totalScore = ttftScore + reliabilityScore + qualityScore - quotaPenalty - uncertaintyPenalty +
            hysteresisBonus + preferenceBonus

        val breakdown = ChatScoreBreakdown(
            predictedTtftP75Ms = predictedTtft,
            ttftMeasured = ttftMeasured,
            ttftScore = ttftScore,
            reliability = reliability,
            reliabilityScore = reliabilityScore,
            qualityPrior = prior,
            qualityScore = qualityScore,
            quotaPressurePenalty = quotaPenalty,
            uncertainty = uncertainty,
            uncertaintyPenalty = uncertaintyPenalty,
            hysteresisBonus = hysteresisBonus,
            preferenceBonus = preferenceBonus,
            meetsQualityFloor = meetsFloor,
            totalScore = totalScore,
        )
        route to breakdown
    }

    val anyMeetsFloor = scored.any { it.second.meetsQualityFloor }
    val sorted = scored.sortedWith(
        // Context evidence first: unknown/prior routes never beat a
        // catalog-known route that fits, whatever their score.
        compareBy<Pair<FreeRoute, ChatScoreBreakdown>> { it.first.contextTier }
        .thenByDescending {
            // Hard tier separation: routes meeting the complexity quality floor ALWAYS outrank routes below it.
            if (anyMeetsFloor && it.second.meetsQualityFloor) 1 else 0
        }.thenByDescending { it.second.totalScore }
            .thenBy { it.second.predictedTtftP75Ms }
            .thenBy { providerFallbackPriority(it.first.provider) }
            .thenBy { it.first.model.modelId }
            .thenBy { it.first.credentialId },
    )

    // 5% exploration ONLY in new, simple chat conversations without PINNED or explicit PREFERRED displacement.
    val canExplore = request.isNewConversation &&
        complexity == ChatRequestComplexity.SIMPLE &&
        request.selectionMode != ModelSelectionMode.PINNED &&
        !(request.selectionMode == ModelSelectionMode.PREFERRED && request.preferredModelId != null) &&
        sorted.size >= 2 &&
        request.explorationRoll in 0.0..<CHAT_EXPLORATION_RATE

    val explorationCandidate = if (canExplore) {
        val leader = sorted.first()
        sorted.drop(1)
            .filter { (route, b) ->
                route.contextTier <= 2 &&
                    b.meetsQualityFloor &&
                    b.reliability >= 0.55 &&
                    b.quotaPressurePenalty == 0.0 &&
                    (routeHealth(route.provider, route.model)?.consecutiveFailures ?: 0) == 0
            }
            .maxWithOrNull(
                compareBy<Pair<FreeRoute, ChatScoreBreakdown>> { it.second.uncertainty }
                    .thenBy { -it.second.predictedTtftP75Ms }
                    .thenBy { it.second.totalScore },
            )
            ?.takeIf { it.first != leader.first }
    } else {
        null
    }

    // Conversation affinity: the route that answered the previous message
    // leads the next one instead of re-ranking from zero into slow routes.
    // It must still meet the quality floor (or no route does) and keep its
    // context tier; failover still covers it if it goes silent.
    val affinityCandidate = if (explorationCandidate == null && !request.isNewConversation &&
        request.lastConversationModelId != null
    ) {
        sorted.firstOrNull { (route, breakdown) ->
            route.model.id == request.lastConversationModelId &&
                (request.lastConversationCredentialId == null ||
                    route.credentialId == request.lastConversationCredentialId) &&
                (breakdown.meetsQualityFloor || !anyMeetsFloor) &&
                // Sticky for ~30 min after it last answered cleanly.
                routeHealth(route.provider, route.model)?.let { health ->
                    health.consecutiveFailures == 0 &&
                        request.now - health.updatedAt in 0..CONVERSATION_AFFINITY_WINDOW_MS
                } != false &&
                route.contextTier <= (sorted.firstOrNull()?.first?.contextTier ?: route.contextTier)
        }?.takeIf { it.first != sorted.firstOrNull()?.first }
    } else {
        null
    }

    val finalOrder = when {
        explorationCandidate != null ->
            listOf(explorationCandidate) + sorted.filterNot { it.first == explorationCandidate.first }
        affinityCandidate != null ->
            listOf(affinityCandidate) + sorted.filterNot { it.first == affinityCandidate.first }
        else -> sorted
    }

    val ranked = finalOrder.mapIndexed { index, (route, breakdown) ->
        val reason = when {
            route.contextTier >= 3 -> AutoSelectionReason.UNKNOWN_CONTEXT_LAST_RESORT
            index == 0 && explorationCandidate != null -> AutoSelectionReason.EXPLORATION
            index == 0 && affinityCandidate != null -> AutoSelectionReason.CONVERSATION_CONTINUITY
            index == 0 && breakdown.preferenceBonus > 0.0 -> {
                val runnerUp = finalOrder.getOrNull(1)?.second
                val withoutBonus = breakdown.totalScore - breakdown.preferenceBonus
                if (runnerUp == null || withoutBonus < runnerUp.totalScore) {
                    AutoSelectionReason.USER_PREFERRED
                } else {
                    primaryReasonWithoutBonus(breakdown, runnerUp, complexity)
                }
            }
            index == 0 && breakdown.hysteresisBonus > 0.0 -> {
                val runnerUp = finalOrder.getOrNull(1)?.second
                val withoutBonus = breakdown.totalScore - breakdown.hysteresisBonus
                if (runnerUp != null && withoutBonus < runnerUp.totalScore) {
                    AutoSelectionReason.CONVERSATION_CONTINUITY
                } else {
                    primaryReasonWithoutBonus(breakdown, runnerUp, complexity)
                }
            }
            index == 0 -> primaryReasonWithoutBonus(breakdown, finalOrder.getOrNull(1)?.second, complexity)
            else -> AutoSelectionReason.BEST_AVAILABLE
        }
        RankedChatRoute(route = route, breakdown = breakdown, reason = reason)
    }

    return ChatRankingDecision(
        complexity = complexity,
        qualityFloor = floor,
        inputBucket = bucket,
        ranked = ranked,
        blocked = eligibility.blocked,
        explorationApplied = explorationCandidate != null,
    )
}

private fun primaryReasonWithoutBonus(
    winner: ChatScoreBreakdown,
    runnerUp: ChatScoreBreakdown?,
    complexity: ChatRequestComplexity,
): AutoSelectionReason {
    if (complexity == ChatRequestComplexity.COMPLEX && winner.meetsQualityFloor) {
        return AutoSelectionReason.BEST_FOR_COMPLEX
    }
    if (winner.ttftMeasured && (runnerUp == null || winner.predictedTtftP75Ms <= runnerUp.predictedTtftP75Ms)) {
        return AutoSelectionReason.FASTEST_MEASURED
    }
    if (winner.ttftMeasured) {
        return AutoSelectionReason.FASTEST_MEASURED
    }
    return AutoSelectionReason.BEST_AVAILABLE
}
