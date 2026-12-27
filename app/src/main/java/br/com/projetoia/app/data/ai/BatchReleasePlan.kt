package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.Settings
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import kotlin.uuid.Uuid

/**
 * Guided batch release: the one-confirmation path out of an empty automatic
 * pool. Pure decision logic — the UI only renders this plan and, on the
 * user's explicit confirmation, applies it. Nothing here grants consent by
 * itself, and PROGRAMMING is never part of the chat batch.
 *
 * Cost rules are unchanged: only confirmed-free routes (readable zero price
 * on the official OpenRouter endpoint, or the keyless starter) enter the
 * batch by default. Unknown-cost models are itemized separately per
 * provider and enter only when the user explicitly acknowledges that
 * provider in the same confirmation. A readable positive (or unreadable)
 * price is excluded outright, acknowledgement or not.
 *
 * Probe rules are unchanged: models that still need a response check are
 * capped at the approved budget shape (4 per provider, 12 total) so the
 * batch never promises more probes than a day allows; the scheduler still
 * enforces the real per-call budget and cooldowns at execution time.
 */
internal const val BATCH_MAX_PROBES_PER_PROVIDER = 4
internal const val BATCH_MAX_PROBES_TOTAL = 12

internal data class BatchReleaseCandidate(
    val provider: ProviderSetting,
    val model: Model,
    val confirmedFree: Boolean,
    /** False when a fresh OK check already exists; consent/approval alone releases it. */
    val needsProbe: Boolean,
)

internal data class BatchReleasePlan(
    /** Routes already eligible for automatic chat right now. */
    val eligibleRouteCount: Int,
    /** Confirmed-free models the confirmation would authorize (PROBE+CHAT) and test. */
    val confirmedFree: List<BatchReleaseCandidate>,
    /** Unknown-cost models, itemized per provider; only enter on explicit per-provider acknowledgement. */
    val unknownCost: List<BatchReleaseCandidate>,
    /** Models kept out because the catalog price is positive or unreadable. */
    val excludedPaidCount: Int,
    /** Distinct configured chat models that are not eligible, for the banner count. */
    val blockedModelCount: Int,
    /** Dominant block reasons among blocked models, most frequent first. */
    val blockReasonCounts: List<Pair<RouteBlockReason, Int>>,
) {
    /**
     * Show the guided-release banner only when automatic chat has nothing to
     * run on and there is something the user can actually release. With any
     * eligible route, no banner — ever.
     */
    val showBanner: Boolean
        get() = eligibleRouteCount == 0 && (confirmedFree.isNotEmpty() || unknownCost.isNotEmpty())

    val probeCount: Int
        get() = (confirmedFree + unknownCost).count { it.needsProbe }
}

internal fun Settings.batchReleasePlan(now: Long = System.currentTimeMillis()): BatchReleasePlan {
    val report = evaluateAutomaticRoutes(
        RouteHardFilterSpec(
            scope = ConsentScope.CHAT,
            minContextTokens = UNKNOWN_CONTEXT_SMALL_REQUEST_MAX_TOKENS,
            now = now,
        ),
    )
    val eligibleModelKeys = report.eligible.mapTo(HashSet()) { it.provider.id to it.model.id }
    val blockedByModel = report.blocked
        .filter { (it.provider.id to it.model.id) !in eligibleModelKeys }
        .groupBy { it.provider.id to it.model.id }
    val reasonCounts = blockedByModel.values
        .map { entries -> entries.first().reason }
        .groupingBy { it }.eachCount()
        .entries.sortedByDescending { it.value }
        .map { it.key to it.value }

    var excludedPaid = 0
    val confirmed = mutableListOf<BatchReleaseCandidate>()
    val unknown = mutableListOf<BatchReleaseCandidate>()
    providers.filter { it.enabled }.forEach { provider ->
        provider.models.forEach { model ->
            if ((provider.id to model.id) in eligibleModelKeys) return@forEach
            if (model.id in freeRouter.excludedModelIds) return@forEach
            if (!canProbeModel(provider, model) || !catalogAllows(provider, model)) return@forEach
            if (!isAutomaticRouteCandidate(provider, model)) {
                // Positive or unreadable catalog price: never in the batch.
                if (model.pricing != null) excludedPaid++
                return@forEach
            }
            val candidate = BatchReleaseCandidate(
                provider = provider,
                model = model,
                confirmedFree = isConfirmedFreeProbe(provider, model),
                needsProbe = provider.resolvedCredentials().none { credential ->
                    modelCheck(credential.provider, model)?.hasFreshOkCheck(now) == true
                },
            )
            if (candidate.confirmedFree) confirmed += candidate else unknown += candidate
        }
    }

    // Cap the models that still need a probe at the approved budget shape,
    // best candidates first; already-checked models cost no probe and stay.
    fun capProbes(candidates: List<BatchReleaseCandidate>, alreadySelectedProbes: Int): List<BatchReleaseCandidate> {
        val sorted = candidates.sortedWith(
            compareBy<BatchReleaseCandidate> { providerFallbackPriority(it.provider) }
                .thenByDescending { routeScore(it.model, "programação código análise") }
                .thenBy { it.model.modelId },
        )
        val probesPerProvider = mutableMapOf<Uuid, Int>()
        var totalProbes = alreadySelectedProbes
        return sorted.filter { candidate ->
            if (!candidate.needsProbe) return@filter true
            val perProvider = probesPerProvider[candidate.provider.id] ?: 0
            if (perProvider >= BATCH_MAX_PROBES_PER_PROVIDER || totalProbes >= BATCH_MAX_PROBES_TOTAL) {
                false
            } else {
                probesPerProvider[candidate.provider.id] = perProvider + 1
                totalProbes++
                true
            }
        }
    }
    val cappedConfirmed = capProbes(confirmed, alreadySelectedProbes = 0)
    val cappedUnknown = capProbes(unknown, alreadySelectedProbes = cappedConfirmed.count { it.needsProbe })

    return BatchReleasePlan(
        eligibleRouteCount = report.eligible.size,
        confirmedFree = cappedConfirmed,
        unknownCost = cappedUnknown,
        excludedPaidCount = excludedPaid,
        blockedModelCount = blockedByModel.size,
        blockReasonCounts = reasonCounts,
    )
}

/**
 * Applies the user's explicit batch confirmation: grants PROBE+CHAT (never
 * PROGRAMMING) for the confirmed-free models plus the unknown-cost models
 * of the providers the user acknowledged, approves them for automatic
 * routing, and turns automatic chat on. Models that then fail their check
 * stay blocked with their reason visible; nothing runs unconsented.
 *
 * Recomputed against the latest settings by the caller: [plan] must come
 * from the same settings snapshot this is applied to, so a model whose
 * price stopped being confirmed-free in between is not silently granted.
 */
internal fun Settings.applyBatchRelease(
    plan: BatchReleasePlan,
    acknowledgedUnknownProviderIds: Set<Uuid>,
    now: Long = System.currentTimeMillis(),
): Settings {
    val selected = plan.confirmedFree +
        plan.unknownCost.filter { it.provider.id in acknowledgedUnknownProviderIds }
    if (selected.isEmpty()) return this
    var next = this
    selected.groupBy { it.provider.id }.forEach { (_, candidates) ->
        val provider = next.providers.firstOrNull { it.id == candidates.first().provider.id }
            ?: return@forEach
        // Re-validate against current settings: provider identity and the
        // confirmed-free evidence must still hold for the default batch.
        if (providerConnectionFingerprint(provider) !=
            providerConnectionFingerprint(candidates.first().provider)
        ) return@forEach
        val models = candidates.mapNotNull { candidate ->
            val current = provider.models.firstOrNull { it.id == candidate.model.id }
                ?: return@mapNotNull null
            if (current.modelId != candidate.model.modelId) return@mapNotNull null
            if (!isAutomaticRouteCandidate(provider, current)) return@mapNotNull null
            if (candidate.confirmedFree && !next.isConfirmedFreeProbe(provider, current)) {
                return@mapNotNull null
            }
            current
        }
        if (models.isNotEmpty()) {
            next = next.grantConsent(provider, models, setOf(ConsentScope.PROBE, ConsentScope.CHAT), now = now)
            next = next.copy(
                freeRouter = next.freeRouter.copy(
                    approvedModelIds = (next.freeRouter.approvedModelIds + models.map { it.id }).distinct(),
                    excludedModelIds = next.freeRouter.excludedModelIds - models.map { it.id }.toSet(),
                ),
            )
        }
    }
    return next.copy(
        freeRouter = next.freeRouter.copy(
            enabled = true,
            selectionMode = ModelSelectionMode.AUTO,
            automaticManagement = true,
            probesPaused = false,
        ),
    )
}
