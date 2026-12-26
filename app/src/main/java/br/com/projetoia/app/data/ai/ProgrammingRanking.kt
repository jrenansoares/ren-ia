package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.Settings
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import kotlin.uuid.Uuid

/** Approved minimum code quality floor for automatic Programming/OpenCode selection. */
internal const val PROGRAMMING_MIN_CODE_QUALITY = 60

/** Minimum known maxOutputTokens when declared by the provider catalog. */
internal const val PROGRAMMING_MIN_OUTPUT_TOKENS = 4_096

internal const val PROGRAMMING_PREFERENCE_BONUS = 8.0

internal data class ProgrammingRankingRequest(
    val task: String = "programação código",
    val preferredModelId: Uuid? = null,
    val selectionMode: ModelSelectionMode = ModelSelectionMode.AUTO,
    val requireVision: Boolean = false,
    val requiredContextTokens: Int = PROGRAMMING_MIN_CONTEXT_TOKENS,
    val requiredOutputTokens: Int = PROGRAMMING_MIN_OUTPUT_TOKENS,
    val now: Long = System.currentTimeMillis(),
)

internal data class ProgrammingScoreBreakdown(
    val qualityPrior: QualityPrior,
    val qualityScore: Double,
    val toolScore: Double,
    val contextScore: Double,
    val reliability: Double,
    val healthScore: Double,
    val quotaPressurePenalty: Double,
    val speedScore: Double,
    val preferenceBonus: Double,
    val totalScore: Double,
)

internal data class RankedProgrammingRoute(
    val route: FreeRoute,
    val breakdown: ProgrammingScoreBreakdown,
)

internal data class ProgrammingRankingDecision(
    val rankedMain: List<RankedProgrammingRoute>,
    val smallModel: RankedProgrammingRoute?,
    val blocked: List<BlockedRoute>,
) {
    val primary: RankedProgrammingRoute? get() = rankedMain.firstOrNull()
    val routes: List<FreeRoute> get() = rankedMain.map { it.route }
    val smallModelRoute: FreeRoute? get() = smallModel?.route
}

/**
 * Hard filter for one logical (provider, credential, model) candidate in Programming/OpenCode.
 * Enforces PROGRAMMING consent, cost policy, non-Pollinations/non-opaque, AGENT tool level
 * (non-expired, no actualModel drift), known context >= max(32k, requiredContextTokens),
 * sufficient output limit, quota/cooldown, and code quality floor 60.
 */
internal fun Settings.evaluateProgrammingRouteBlockReason(
    fullProvider: ProviderSetting,
    credential: ResolvedCredential,
    model: Model,
    request: ProgrammingRankingRequest = ProgrammingRankingRequest(),
): RouteBlockReason? {
    val credProvider = credential.provider
    if (isPollinationsAnonymousProvider(credProvider) ||
        isOpaqueAlias(credProvider, model) ||
        costState(credProvider, model) == CostState.KEYLESS_LIMITED
    ) {
        return RouteBlockReason.POLLINATIONS_OR_OPAQUE_DISALLOWED
    }

    val effectiveMinContext = maxOf(PROGRAMMING_MIN_CONTEXT_TOKENS, request.requiredContextTokens)
    val pinnedId = if (request.selectionMode == ModelSelectionMode.PINNED) request.preferredModelId else null
    // PINNED without a selected model pins nothing: it must never degrade
    // into automatic selection of some other model.
    if (request.selectionMode == ModelSelectionMode.PINNED && pinnedId == null) {
        return RouteBlockReason.NOT_PINNED_MODEL
    }

    val baseReason = evaluateRouteBlockReason(
        fullProvider = fullProvider,
        credential = credential,
        model = model,
        spec = RouteHardFilterSpec(
            scope = ConsentScope.PROGRAMMING,
            requireVision = request.requireVision,
            requireTools = false, // Strictly checked below at AGENT level
            minContextTokens = effectiveMinContext,
            pinnedModelId = pinnedId,
            now = request.now,
        ),
    )
    if (baseReason != null) return baseReason

    // Explicit cost state required: PROGRAMMING consent (sending project code)
    // is not by itself a cost authorization. Unknown cost only enters with a
    // confirmed zero price, a declared free tier, or the explicit cost
    // acknowledgment behind PROBE/CHAT consent. Positive or unreadable
    // catalog prices already blocked above and stay blocked.
    val cost = costState(credProvider, model)
    val explicitCost = cost == CostState.ZERO_PRICE_CONFIRMED ||
        cost == CostState.FREE_TIER_USER_AUTHORIZED ||
        hasCostAcknowledged(credProvider, model)
    if (!explicitCost) return RouteBlockReason.UNKNOWN_COST_NOT_AUTHORIZED

    // Output capacity must be known: an undeclared limit is never treated as
    // sufficient (and never announced to OpenCode as an invented number).
    val declaredMaxOutput = model.maxOutputTokens
        ?: return RouteBlockReason.UNKNOWN_OUTPUT_TOKENS
    if (declaredMaxOutput < request.requiredOutputTokens) {
        return RouteBlockReason.INSUFFICIENT_OUTPUT_TOKENS
    }

    // Only non-expired, non-invalidated AGENT tool verification may enter Programming/OpenCode.
    val check = modelCheck(credProvider, model)
    val effectiveLevel = effectiveToolLevel(credProvider, model, request.now)
    if (effectiveLevel != ToolCapabilityLevel.AGENT) {
        val rawWasAgent = check?.rawToolLevel() == ToolCapabilityLevel.AGENT
        return if (rawWasAgent) {
            RouteBlockReason.TOOL_VERIFICATION_EXPIRED
        } else {
            RouteBlockReason.INSUFFICIENT_TOOL_LEVEL
        }
    }

    // Code quality floor 60 applies in every selection mode, PINNED included:
    // native Programming and OpenCode treat a pinned model the same way, so
    // pinning never smuggles a below-floor model into a coding step.
    val prior = effectiveQualityPrior(credProvider, model)
    if (prior.codingScore < PROGRAMMING_MIN_CODE_QUALITY) {
        return RouteBlockReason.BELOW_CODE_QUALITY_FLOOR
    }

    return null
}

private fun Settings.aggregateProgrammingTelemetry(
    provider: ProviderSetting,
    model: Model,
    now: Long,
): Triple<Double, Double, Double> {
    // Returns (reliability, toolFailureRate, predictedLatencyMs)
    val progStats = routeTelemetryForMode(provider, model, TelemetryMode.PROGRAMMING).map { it.decayedAt(now) }
    var successes = 0.0
    var failures = 0.0
    var toolFailures = 0.0
    var latencySum = 0.0
    var latencyWeight = 0.0
    progStats.forEach { stats ->
        successes += stats.decayedSuccesses
        failures += stats.decayedFailures
        toolFailures += stats.decayedToolFailures
        val sampleLat = stats.estimatedTtftP75Ms(now) ?: stats.totalLatencyMeanMs.takeIf { it > 0.0 && stats.totalLatencyWeight > 1e-6 }
        val w = stats.ttftWeight.takeIf { it > 1e-6 } ?: stats.totalLatencyWeight
        if (sampleLat != null && w > 1e-6) {
            latencySum += sampleLat * w
            latencyWeight += w
        }
    }
    if (latencyWeight <= 1e-6) {
        // Fallback to CHAT TTFT p75 only for the low-weight speed tiebreaker.
        val chatStats = routeTelemetryForMode(provider, model, TelemetryMode.CHAT).map { it.decayedAt(now) }
        chatStats.forEach { stats ->
            val p75 = stats.estimatedTtftP75Ms(now)
            if (p75 != null && stats.ttftWeight > 1e-6) {
                latencySum += p75 * stats.ttftWeight
                latencyWeight += stats.ttftWeight
            }
        }
    }
    val reliability = (successes + 2.0) / (successes + failures + 3.0)
    val totalObs = successes + failures
    val toolFailRate = if (totalObs > 1e-6) (toolFailures / totalObs).coerceIn(0.0, 1.0) else 0.0
    val predictedLatency = if (latencyWeight > 1e-6) latencySum / latencyWeight else 2_500.0
    return Triple(reliability, toolFailRate, predictedLatency)
}

/**
 * Ranks Programming/OpenCode routes with priority order:
 * 1) Code quality (floor 60), 2) Agent tool reliability, 3) Known context & output capacity,
 * 4) Health (14d half-life) & quota headroom, 5) Speed strictly last.
 * Also selects a separate eligible [ProgrammingRankingDecision.smallModel] route for lightweight tasks.
 */
internal fun Settings.rankProgrammingRoutes(
    request: ProgrammingRankingRequest = ProgrammingRankingRequest(),
): ProgrammingRankingDecision {
    val eligible = mutableListOf<FreeRoute>()
    val blocked = mutableListOf<BlockedRoute>()

    providers.forEach { fullProvider ->
        fullProvider.resolvedCredentials().forEach { credential ->
            fullProvider.models.forEach { model ->
                val reason = evaluateProgrammingRouteBlockReason(fullProvider, credential, model, request)
                if (reason == null) {
                    eligible += FreeRoute(
                        provider = credential.provider,
                        model = model,
                        toolsVerified = true,
                        credentialId = credential.credentialId,
                        selectionReason = AutoSelectionReason.BEST_FOR_COMPLEX,
                        toolLevel = ToolCapabilityLevel.AGENT,
                    )
                } else {
                    blocked += BlockedRoute(
                        provider = credential.provider,
                        model = model,
                        credentialId = credential.credentialId,
                        reason = reason,
                    )
                }
            }
        }
    }

    if (eligible.isEmpty()) {
        return ProgrammingRankingDecision(rankedMain = emptyList(), smallModel = null, blocked = blocked)
    }

    val scored = eligible.map { route ->
        val prior = effectiveQualityPrior(route.provider, route.model)
        val reasoningBoost = if (ModelAbility.REASONING in route.model.abilities) 2.0 else 0.0
        // 1. Quality (dominant: up to 52 pts)
        val qualityScore = prior.codingScore * 0.50 + reasoningBoost

        // 2. Agent tool capability & reliability (up to 18 pts)
        val (reliability, toolFailRate, predictedLatencyMs) = aggregateProgrammingTelemetry(
            route.provider,
            route.model,
            request.now,
        )
        val check = modelCheck(route.provider, route.model)
        val verifiedAt = check?.toolVerifiedAt?.takeIf { it > 0L } ?: check?.checkedAt ?: request.now
        val ageRatio = ((request.now - verifiedAt).coerceAtLeast(0L).toDouble() / TOOL_VERIFICATION_TTL_MS.toDouble())
            .coerceIn(0.0, 1.0)
        val toolScore = (18.0 - (toolFailRate * 14.0) - (ageRatio * 2.0)).coerceIn(0.0, 18.0)

        // 3. Context & output capacity (up to 14 pts)
        val ctx = route.model.contextLength ?: 0
        val ctxBase = when {
            ctx >= 256_000 -> 12.0
            ctx >= 128_000 -> 10.0
            ctx >= 64_000 -> 7.0
            else -> 4.0
        }
        val outBonus = when {
            (route.model.maxOutputTokens ?: 0) >= 8_192 -> 2.0
            (route.model.maxOutputTokens ?: 0) >= 4_096 -> 1.0
            else -> 0.0
        }
        val contextScore = ctxBase + outBonus

        // 4. Health & quota pressure (+14 / -32 max)
        val consecutiveFailures = routeHealth(route.provider, route.model)?.consecutiveFailures ?: 0
        val healthScore = (reliability * 14.0) - (consecutiveFailures * 4.0).coerceAtMost(14.0)
        val quotaPenalty = computeQuotaPressurePenalty(route.provider, route.model, request.now)

        // 5. Speed strictly last (small bounded tiebreaker: 0..3.5 pts)
        val speedScore = 3.5 / (1.0 + (predictedLatencyMs / 2_500.0))

        val isPreferred = request.selectionMode == ModelSelectionMode.PREFERRED &&
            request.preferredModelId != null &&
            route.model.id == request.preferredModelId
        val prefBonus = if (isPreferred && quotaPenalty < 10.0 && consecutiveFailures == 0) {
            PROGRAMMING_PREFERENCE_BONUS
        } else {
            0.0
        }

        val total = qualityScore + toolScore + contextScore + healthScore - quotaPenalty + speedScore + prefBonus
        val breakdown = ProgrammingScoreBreakdown(
            qualityPrior = prior,
            qualityScore = qualityScore,
            toolScore = toolScore,
            contextScore = contextScore,
            reliability = reliability,
            healthScore = healthScore,
            quotaPressurePenalty = quotaPenalty,
            speedScore = speedScore,
            preferenceBonus = prefBonus,
            totalScore = total,
        )
        Triple(route.copy(predictedTtftP75Ms = predictedLatencyMs), breakdown, predictedLatencyMs)
    }

    val rankedMain = scored.sortedWith(
        compareByDescending<Triple<FreeRoute, ProgrammingScoreBreakdown, Double>> { it.second.totalScore }
            .thenByDescending { it.second.qualityScore }
            .thenByDescending { it.first.model.contextLength ?: 0 }
            .thenBy { providerFallbackPriority(it.first.provider) }
            .thenBy { it.first.credentialId },
    ).map { (route, breakdown, _) ->
        RankedProgrammingRoute(route = route, breakdown = breakdown)
    }

    // Separate small_model selection from the SAME eligible, consented, AGENT, >=32k pool.
    // In PINNED mode, small_model MUST stay on the pinned model (never silently switch).
    // Otherwise small_model is guaranteed distinct from the primary whenever
    // another eligible model exists; it only falls back to the primary when
    // the primary is the sole eligible model.
    val smallModel = if (request.selectionMode == ModelSelectionMode.PINNED) {
        rankedMain.firstOrNull()
    } else {
        val primaryId = rankedMain.first().route.model.id
        val distinctCandidates = scored.filter { it.first.model.id != primaryId }
        if (distinctCandidates.isEmpty()) {
            rankedMain.firstOrNull()
        } else {
            val smallChoice = distinctCandidates.maxWithOrNull(
                compareBy<Triple<FreeRoute, ProgrammingScoreBreakdown, Double>> { (_, breakdown, latencyMs) ->
                    val speedPts = 40.0 / (1.0 + (latencyMs / 1_200.0))
                    val reliabilityPts = breakdown.reliability * 20.0
                    val qualityPts = breakdown.qualityPrior.codingScore * 0.15
                    speedPts + reliabilityPts + qualityPts - breakdown.quotaPressurePenalty
                }.thenByDescending { it.second.totalScore },
            )
            smallChoice?.let { (route, breakdown, _) ->
                RankedProgrammingRoute(route = route, breakdown = breakdown)
            } ?: rankedMain.firstOrNull()
        }
    }

    return ProgrammingRankingDecision(
        rankedMain = rankedMain,
        smallModel = smallModel,
        blocked = blocked,
    )
}
