package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.Settings
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderHttpException
import me.rerere.ai.provider.ProviderResponseMetadata
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.RateLimitInfo
import kotlin.uuid.Uuid

private const val MAX_COOLDOWN_MS = 86_400_000L

/** Structured failure taxonomy for passive telemetry, cooldown policy, and failover. */
@Serializable
enum class FailureClass {
    AUTH,
    BILLING_OR_CREDITS,
    RATE_LIMIT,
    NOT_FOUND_OR_DEPRECATED,
    BAD_REQUEST_OR_CAPABILITY,
    TIMEOUT,
    SERVER_ERROR,
    NETWORK,
    EMPTY_OUTPUT,
    INVALID_TOOL_CALL,
    UNKNOWN,
}

/** Blast radius of a failure cooldown. Never crosses unrelated credentials. */
@Serializable
enum class CooldownScope {
    NONE,
    ROUTE,
    CREDENTIAL,
}

internal data class FailureClassification(
    val failureClass: FailureClass,
    val cooldownScope: CooldownScope,
    val cooldownMs: Long,
)

/**
 * Persisted quota and cooldown metadata for one route (modelId != null) or
 * one credential (modelId == null). Stores only numeric counters, timestamps
 * and failure classes — never secrets, headers, prompts or response bodies.
 */
@Serializable
data class RouteQuotaState(
    val providerId: Uuid,
    val credentialId: String,
    val modelId: Uuid? = null,
    val remainingRequests: Long? = null,
    val limitRequests: Long? = null,
    val resetRequestsAtMs: Long? = null,
    val remainingTokens: Long? = null,
    val limitTokens: Long? = null,
    val resetTokensAtMs: Long? = null,
    val retryAfterUntilMs: Long? = null,
    val cooldownUntil: Long = 0L,
    val lastFailureClass: FailureClass? = null,
    val updatedAt: Long = 0L,
)

internal fun sanitizeObservedModel(raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty() || trimmed.length > 200) return null
    if (trimmed.any { it.isISOControl() }) return null
    return trimmed
}

internal fun classifyRoutingFailure(
    error: Throwable? = null,
    httpStatus: Int? = error?.let(::routingFailureCode),
    semanticFailure: FailureClass? = null,
    consecutiveFailures: Int = 0,
    retryAfterMs: Long? = (error as? ProviderHttpException)?.retryAfterMs,
    rateLimit: RateLimitInfo? = (error as? ProviderHttpException)?.metadata?.rateLimit,
): FailureClassification {
    val failureClass = semanticFailure ?: when {
        httpStatus == 401 || httpStatus == 403 -> FailureClass.AUTH
        httpStatus == 402 -> FailureClass.BILLING_OR_CREDITS
        httpStatus == 429 -> FailureClass.RATE_LIMIT
        httpStatus == 404 || httpStatus == 410 -> FailureClass.NOT_FOUND_OR_DEPRECATED
        httpStatus == 400 || httpStatus == 422 -> FailureClass.BAD_REQUEST_OR_CAPABILITY
        httpStatus == 408 || httpStatus == 504 -> FailureClass.TIMEOUT
        httpStatus != null && httpStatus in 500..599 -> FailureClass.SERVER_ERROR
        error is TimeoutCancellationException || error is SocketTimeoutException -> FailureClass.TIMEOUT
        error is IOException -> FailureClass.NETWORK
        else -> FailureClass.UNKNOWN
    }

    val scope = when (failureClass) {
        FailureClass.AUTH, FailureClass.BILLING_OR_CREDITS -> CooldownScope.CREDENTIAL
        FailureClass.RATE_LIMIT,
        FailureClass.NOT_FOUND_OR_DEPRECATED,
        FailureClass.BAD_REQUEST_OR_CAPABILITY,
        FailureClass.TIMEOUT,
        FailureClass.SERVER_ERROR,
        FailureClass.NETWORK,
        FailureClass.EMPTY_OUTPUT,
        FailureClass.INVALID_TOOL_CALL,
        FailureClass.UNKNOWN -> CooldownScope.ROUTE
    }

    val effectiveRetryAfter = (retryAfterMs ?: rateLimit?.retryAfterMs)
        ?.coerceIn(1_000L, MAX_COOLDOWN_MS)

    val rateLimitResetDelay = if (failureClass == FailureClass.RATE_LIMIT) {
        listOfNotNull(
            rateLimit?.resetRequestsMs?.takeIf { rateLimit.remainingRequests == 0L || rateLimit.remainingRequests == null },
            rateLimit?.resetTokensMs?.takeIf { rateLimit.remainingTokens == 0L || rateLimit.remainingTokens == null },
        ).maxOrNull()?.coerceIn(1_000L, MAX_COOLDOWN_MS)
    } else null

    val delay = effectiveRetryAfter ?: rateLimitResetDelay ?: when (failureClass) {
        FailureClass.AUTH -> 15 * 60_000L
        FailureClass.BILLING_OR_CREDITS -> 60 * 60_000L
        FailureClass.NOT_FOUND_OR_DEPRECATED -> 12 * 60 * 60_000L
        FailureClass.BAD_REQUEST_OR_CAPABILITY -> 5 * 60_000L
        FailureClass.RATE_LIMIT -> (60_000L * (consecutiveFailures + 1)).coerceAtMost(15 * 60_000L)
        FailureClass.TIMEOUT,
        FailureClass.SERVER_ERROR,
        FailureClass.NETWORK -> 90_000L
        FailureClass.EMPTY_OUTPUT,
        FailureClass.INVALID_TOOL_CALL,
        FailureClass.UNKNOWN -> 15_000L
    }

    return FailureClassification(
        failureClass = failureClass,
        cooldownScope = scope,
        cooldownMs = delay,
    )
}

// Quota lookups run per model during ranking/composition; scanning every
// quota record per model is quadratic on a big upgrade. Same per-instance
// index as checks/health (see routeRecordIndex), keyed by provider+model
// with null model for the credential-wide record. Last record still wins.
private fun Settings.quotaIndex(): Map<Pair<Uuid, Uuid?>, List<RouteQuotaState>> =
    routeRecordIndexBy(freeRouter.quotaStates, "quota", freeRouter.quotaStates) {
        it.providerId to it.modelId
    }

internal fun Settings.routeQuotaState(provider: ProviderSetting, model: Model): RouteQuotaState? {
    val credentialIds = provider.resolvedCredentials().map { it.credentialId }.toSet()
    if (credentialIds.isEmpty()) return null
    return quotaIndex()[provider.id to model.id].orEmpty().lastOrNull {
        it.credentialId in credentialIds
    }
}

internal fun Settings.credentialQuotaState(provider: ProviderSetting): RouteQuotaState? {
    val credentialIds = provider.resolvedCredentials().map { it.credentialId }.toSet()
    if (credentialIds.isEmpty()) return null
    return quotaIndex()[provider.id to null].orEmpty().lastOrNull {
        it.credentialId in credentialIds
    }
}

internal fun Settings.effectiveRouteCooldownUntil(provider: ProviderSetting, model: Model): Long {
    val healthCooldown = routeHealth(provider, model)?.cooldownUntil ?: 0L
    val routeQuota = routeQuotaState(provider, model)
    val credentialQuota = credentialQuotaState(provider)
    return maxOf(
        healthCooldown,
        routeQuota?.cooldownUntil ?: 0L,
        routeQuota?.retryAfterUntilMs ?: 0L,
        credentialQuota?.cooldownUntil ?: 0L,
        credentialQuota?.retryAfterUntilMs ?: 0L,
    )
}

internal fun Settings.isCredentialInCooldown(
    provider: ProviderSetting,
    now: Long = System.currentTimeMillis(),
): Boolean {
    val credentialQuota = credentialQuotaState(provider) ?: return false
    return maxOf(credentialQuota.cooldownUntil, credentialQuota.retryAfterUntilMs ?: 0L) > now
}

internal fun mergeRateLimitIntoQuotaState(
    previous: RouteQuotaState?,
    providerId: Uuid,
    credentialId: String,
    modelId: Uuid?,
    rateLimit: RateLimitInfo?,
    succeeded: Boolean,
    retryAfterUntilMs: Long?,
    cooldownUntil: Long,
    failureClass: FailureClass?,
    now: Long,
): RouteQuotaState {
    val base = previous ?: RouteQuotaState(providerId = providerId, credentialId = credentialId, modelId = modelId)
    val resetRequestsAt = rateLimit?.resetRequestsMs?.let { now + it }
        ?: base.resetRequestsAtMs?.takeIf { it > now }
    val resetTokensAt = rateLimit?.resetTokensMs?.let { now + it }
        ?: base.resetTokensAtMs?.takeIf { it > now }
    return base.copy(
        remainingRequests = rateLimit?.remainingRequests ?: base.remainingRequests?.takeIf { resetRequestsAt == null || resetRequestsAt > now },
        limitRequests = rateLimit?.limitRequests ?: base.limitRequests,
        resetRequestsAtMs = resetRequestsAt,
        remainingTokens = rateLimit?.remainingTokens ?: base.remainingTokens?.takeIf { resetTokensAt == null || resetTokensAt > now },
        limitTokens = rateLimit?.limitTokens ?: base.limitTokens,
        resetTokensAtMs = resetTokensAt,
        retryAfterUntilMs = if (succeeded) null else retryAfterUntilMs ?: base.retryAfterUntilMs?.takeIf { it > now },
        cooldownUntil = if (succeeded) 0L else maxOf(cooldownUntil, base.cooldownUntil),
        lastFailureClass = if (succeeded) null else failureClass ?: base.lastFailureClass,
        updatedAt = now,
    )
}

internal fun ProviderResponseMetadata?.mergedWithActualModel(modelFromFinish: String?): ProviderResponseMetadata? {
    val actual = sanitizeObservedModel(modelFromFinish) ?: sanitizeObservedModel(this?.actualModel)
    if (this == null && actual == null) return null
    return (this ?: ProviderResponseMetadata()).copy(actualModel = actual)
}
