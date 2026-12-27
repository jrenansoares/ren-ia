package br.com.projetoia.app.data.ai

import me.rerere.ai.provider.ProviderHttpException

/**
 * Why a chat turn that hit HTTP 429 could not simply fail over, so the UI
 * can explain it in plain language instead of showing the raw provider
 * error. Decided from the turn's own routing state, never guessed.
 */
internal enum class RateLimitContext {
    /** Model pinned by the user: never swapped silently, by design. */
    PINNED,

    /** Automatic routing off: the manually selected model ran alone. */
    MANUAL_ROUTER_OFF,

    /**
     * Automatic routing on, but the eligible pool was empty (typically
     * reconsent / verification / cost authorization still pending after
     * the scoped-consent migration), so the selected model ran directly
     * with nothing to fail over to.
     */
    AUTO_POOL_EMPTY,

    /** Automatic routing on with routes, but no failover was possible. */
    AUTO_NO_FAILOVER,
}

internal data class RateLimitFailure(
    val context: RateLimitContext,
    val retryAfterMs: Long?,
    /** Dominant block reasons when [context] is AUTO_POOL_EMPTY. */
    val poolBlockReasons: List<RouteBlockReason> = emptyList(),
)

/** The 429 in the cause chain, if this failure is a rate limit. */
internal fun rateLimitException(error: Throwable): ProviderHttpException? {
    var current: Throwable? = error
    val seen = mutableSetOf<Throwable>()
    while (current != null && seen.add(current)) {
        if (current is ProviderHttpException && current.statusCode == 429) return current
        current = current.cause
    }
    return null
}

internal fun isRateLimitFailure(error: Throwable): Boolean =
    rateLimitException(error) != null || routingFailureCode(error) == 429

/**
 * Classifies a turn failure for user-facing explanation. Returns null when
 * the failure is not a 429, leaving the original error untouched.
 */
internal fun rateLimitFailure(
    error: Throwable,
    selectionMode: ModelSelectionMode,
    freeRouterEnabled: Boolean,
    automaticPoolBlockedReasons: List<RouteBlockReason> = emptyList(),
    automaticPoolWasEmpty: Boolean = false,
): RateLimitFailure? {
    if (!isRateLimitFailure(error)) return null
    val context = when {
        selectionMode == ModelSelectionMode.PINNED -> RateLimitContext.PINNED
        !freeRouterEnabled -> RateLimitContext.MANUAL_ROUTER_OFF
        automaticPoolWasEmpty -> RateLimitContext.AUTO_POOL_EMPTY
        else -> RateLimitContext.AUTO_NO_FAILOVER
    }
    return RateLimitFailure(
        context = context,
        retryAfterMs = rateLimitException(error)?.retryAfterMs,
        poolBlockReasons = if (context == RateLimitContext.AUTO_POOL_EMPTY) {
            dominantPoolBlockReasons(automaticPoolBlockedReasons)
        } else {
            emptyList()
        },
    )
}

/**
 * The block reasons worth naming to the user, most actionable first:
 * missing consent/approval/verification/cost authorization (fixable in
 * Automatic AI routing) before transient cooldown/quota states.
 */
internal fun dominantPoolBlockReasons(reasons: List<RouteBlockReason>): List<RouteBlockReason> {
    val actionable = listOf(
        RouteBlockReason.MISSING_CONSENT,
        RouteBlockReason.NOT_APPROVED,
        RouteBlockReason.NOT_VERIFIED_CHECK,
        RouteBlockReason.UNKNOWN_COST_NOT_AUTHORIZED,
        RouteBlockReason.PAID_OR_UNREADABLE_PRICE,
        RouteBlockReason.QUOTA_EXHAUSTED,
        RouteBlockReason.ROUTE_IN_COOLDOWN,
        RouteBlockReason.CREDENTIAL_IN_COOLDOWN,
        RouteBlockReason.PROVIDER_UNAVAILABLE,
    )
    return actionable.filter { it in reasons }
}

/** Whole seconds to wait, rounded up; null when unknown or already due. */
internal fun retryAfterSeconds(retryAfterMs: Long?): Long? =
    retryAfterMs?.takeIf { it > 0 }?.let { (it + 999) / 1_000 }
