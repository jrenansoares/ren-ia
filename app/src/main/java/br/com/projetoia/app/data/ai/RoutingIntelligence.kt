package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.SettingsStore
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import kotlin.uuid.Uuid

private val routingJson = Json { encodeDefaults = true; explicitNulls = false }

/**
 * Connection identity: endpoint, API mode and every credential in the field.
 * Renaming the provider does not change it; changing key or endpoint does.
 */
internal fun providerConnectionFingerprint(provider: ProviderSetting): String {
    val material = provider.resolvedCredentials().joinToString("\n") { it.credentialId }
    return MessageDigest.getInstance("SHA-256")
        .digest("ren-connection-v1\n$material".toByteArray())
        .joinToString("") { "%02x".format(it) }
}

/** Pre-Fase-0 connection fingerprint, only to recognize legacy records. */
internal fun legacyProviderConnectionFingerprint(provider: ProviderSetting): String =
    identityMemo(provider, "legacy-connection") {
        MessageDigest.getInstance("SHA-256")
            .digest(routingJson.encodeToString<ProviderSetting>(provider.copyProvider(models = emptyList())).toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

@Serializable
data class ProviderCatalogState(
    val providerId: Uuid,
    val fingerprint: String,
    val attemptedAt: Long,
    val checkedAt: Long = 0,
    val status: ModelCheckStatus,
    val httpStatus: Int? = null,
    val missingModelIds: List<String> = emptyList(),
    val modelCount: Int = 0,
)

@Serializable
data class ProviderRoutingAuthorization(val providerId: Uuid, val fingerprint: String)

@Serializable
data class ModelRouteHealth(
    val providerId: Uuid,
    val modelId: Uuid,
    val fingerprint: String,
    val successes: Int = 0,
    val failures: Int = 0,
    val responseMs: Long = 0,
    val consecutiveFailures: Int = 0,
    val cooldownUntil: Long = 0,
    val lastHttpStatus: Int? = null,
    val updatedAt: Long = 0,
    /** Logical credential this health belongs to. Empty only in legacy records. */
    val credentialId: String = "",
    val lastFailureClass: FailureClass? = null,
    val lastCooldownScope: CooldownScope? = null,
    val lastActualModel: String? = null,
)

internal fun Settings.catalogState(provider: ProviderSetting): ProviderCatalogState? {
    // Fingerprints once per lookup, not once per stored catalog: this runs
    // per model on the main thread (see routeRecordIndex).
    val candidates = freeRouter.catalogs.filter { it.providerId == provider.id }
    if (candidates.isEmpty()) return null
    val fingerprints = setOf(
        providerCatalogFingerprint(provider),
        providerConnectionFingerprint(provider),
        legacyProviderConnectionFingerprint(provider),
    )
    return candidates.lastOrNull { it.fingerprint in fingerprints }
}

internal fun Settings.catalogAllows(provider: ProviderSetting, model: Model): Boolean =
    catalogState(provider)?.let { catalog ->
        model.modelId !in catalog.missingModelIds || (modelCheck(provider, model)?.let {
            it.status == ModelCheckStatus.OK && it.checkedAt > catalog.checkedAt
        } == true)
    } != false
internal fun Settings.providerReady(provider: ProviderSetting, now: Long = System.currentTimeMillis()): Boolean = catalogState(provider)?.let {
    it.httpStatus !in setOf(401, 402) || now - it.attemptedAt >= 15 * 60_000L
} != false
internal fun Settings.routeHealth(provider: ProviderSetting, model: Model): ModelRouteHealth? {
    // Single-credential copies match exactly; a full multi-key provider
    // matches any of its credentials (provider-level UI), never just the first.
    val credentials = provider.resolvedCredentials()
    val candidates = routeRecordIndex(
        freeRouter.routeHealth, "health", freeRouter.routeHealth, { it.providerId }, { it.modelId },
    )[provider.id to model.id].orEmpty()
    val fingerprintByCredential = HashMap<String, String>()
    var legacyFingerprint: String? = null
    return candidates.lastOrNull { health ->
        when {
            health.credentialId.isNotEmpty() ->
                credentials.any { credential ->
                    credential.credentialId == health.credentialId &&
                        health.fingerprint == fingerprintByCredential.getOrPut(credential.credentialId) {
                            modelCheckFingerprint(credential.provider, model)
                        }
                }
            else -> credentials.size == 1 &&
                health.fingerprint == (legacyFingerprint
                    ?: legacyModelCheckFingerprint(provider, model).also { legacyFingerprint = it })
        }
    }
}
internal fun routeLearningScore(health: ModelRouteHealth?): Int {
    if (health == null) return 0
    val reliability = (health.successes + 2.0) / (health.successes + health.failures + 3.0)
    val speed = if (health.responseMs > 0) (10_000L / health.responseMs.coerceAtLeast(500)).coerceAtMost(20).toInt() else 0
    return (reliability * 40).toInt() - 26 + speed - health.consecutiveFailures * 8
}

internal data class RouteObservation(
    val succeeded: Boolean,
    val durationMs: Long,
    val httpStatus: Int? = null,
    val retryAfterMs: Long? = null,
    val responseMetadata: me.rerere.ai.provider.ProviderResponseMetadata? = null,
    val actualModel: String? = null,
    val failureClass: FailureClass? = null,
    val cooldownScope: CooldownScope? = null,
    val mode: TelemetryMode = TelemetryMode.CHAT,
    val inputBucket: InputSizeBucket = InputSizeBucket.SHORT,
    /** Meaningful output TTFT (excludes metadata chunks and reasoning deltas). Null for non-streaming calls. */
    val meaningfulTtftMs: Long? = null,
    /** First reasoning token latency, kept separate from meaningful TTFT. */
    val reasoningTtftMs: Long? = null,
    /** Total request latency in ms. */
    val totalLatencyMs: Long? = null,
    val completionTokens: Int? = null,
    val outputTokensPerSecond: Double? = null,
    val observationWeight: Double = 1.0,
    val emptyOutput: Boolean = false,
)

internal fun Settings.recordRouteObservation(route: FreeRoute, observation: RouteObservation, now: Long = System.currentTimeMillis()): Settings {
    val provider = providers.firstOrNull { it.id == route.provider.id } ?: return this
    val model = provider.models.firstOrNull { it.id == route.model.id } ?: return this
    val allCredentials = provider.resolvedCredentials()
    val credential = allCredentials.firstOrNull {
        route.credentialId.isEmpty() || it.credentialId == route.credentialId
    } ?: return this
    val fingerprint = modelCheckFingerprint(credential.provider, model)
    if (fingerprint != modelCheckFingerprint(route.provider, route.model)) return this
    val previous = routeHealth(credential.provider, model)
        ?: ModelRouteHealth(provider.id, model.id, fingerprint, credentialId = credential.credentialId)
    val effectiveHttpStatus = observation.httpStatus ?: observation.responseMetadata?.httpStatus
    val rateLimit = observation.responseMetadata?.rateLimit
    val effectiveRetryAfter = observation.retryAfterMs ?: rateLimit?.retryAfterMs
    val semanticEmpty = observation.emptyOutput || observation.failureClass == FailureClass.EMPTY_OUTPUT
    val effectiveSucceeded = observation.succeeded && !semanticEmpty && observation.failureClass != FailureClass.INVALID_TOOL_CALL
    val effectiveSemanticClass = if (semanticEmpty) FailureClass.EMPTY_OUTPUT else observation.failureClass
    val classification = if (effectiveSucceeded) null else classifyRoutingFailure(
        httpStatus = effectiveHttpStatus,
        semanticFailure = effectiveSemanticClass,
        consecutiveFailures = previous.consecutiveFailures,
        retryAfterMs = effectiveRetryAfter,
        rateLimit = rateLimit,
    )
    val effectiveScope = if (effectiveSucceeded) CooldownScope.NONE else (observation.cooldownScope ?: classification!!.cooldownScope)
    val delay = if (effectiveSucceeded) 0L else classification!!.cooldownMs
    val observedActualModel = sanitizeObservedModel(observation.actualModel ?: observation.responseMetadata?.actualModel)
    val next = previous.copy(
        fingerprint = fingerprint,
        credentialId = credential.credentialId,
        successes = (previous.successes + if (effectiveSucceeded) 1 else 0).coerceAtMost(10_000),
        failures = (previous.failures + if (effectiveSucceeded) 0 else 1).coerceAtMost(10_000),
        responseMs = if (!effectiveSucceeded) previous.responseMs else if (previous.responseMs == 0L) observation.durationMs.coerceAtLeast(1) else (previous.responseMs * 3 + observation.durationMs.coerceAtLeast(1)) / 4,
        consecutiveFailures = if (effectiveSucceeded) 0 else (previous.consecutiveFailures + 1).coerceAtMost(100),
        cooldownUntil = now + delay,
        lastHttpStatus = effectiveHttpStatus,
        updatedAt = now,
        lastFailureClass = if (effectiveSucceeded) null else classification?.failureClass,
        lastCooldownScope = effectiveScope,
        lastActualModel = observedActualModel ?: previous.lastActualModel,
    )

    val normalizedObservation = observation.copy(
        succeeded = effectiveSucceeded,
        failureClass = if (effectiveSucceeded) null else classification?.failureClass,
        emptyOutput = semanticEmpty,
        totalLatencyMs = observation.totalLatencyMs ?: observation.durationMs.takeIf { it > 0L },
    )
    val previousTelemetry = freeRouter.routeTelemetry.lastOrNull { stats ->
        stats.providerId == provider.id &&
            stats.credentialId == credential.credentialId &&
            stats.modelId == model.id &&
            stats.mode == observation.mode &&
            stats.inputBucket == observation.inputBucket
    }?.takeIf { it.fingerprint == fingerprint }
        ?: RouteTelemetryStats(
            providerId = provider.id,
            credentialId = credential.credentialId,
            modelId = model.id,
            fingerprint = fingerprint,
            mode = observation.mode,
            inputBucket = observation.inputBucket,
        )
    val nextTelemetry = previousTelemetry.withObservation(normalizedObservation, now)
    val updatedTelemetryList = freeRouter.routeTelemetry.filterNot { stats ->
        stats.providerId == provider.id &&
            stats.credentialId == credential.credentialId &&
            stats.modelId == model.id &&
            stats.mode == observation.mode &&
            stats.inputBucket == observation.inputBucket
    } + nextTelemetry

    var quotaStates = freeRouter.quotaStates
    val retryAfterUntil = if (!effectiveSucceeded && effectiveRetryAfter != null) {
        now + effectiveRetryAfter.coerceIn(1_000L, 86_400_000L)
    } else null
    if (rateLimit != null || retryAfterUntil != null || (!effectiveSucceeded && effectiveScope == CooldownScope.ROUTE && classification?.failureClass == FailureClass.RATE_LIMIT)) {
        val prevRouteQuota = quotaStates.lastOrNull {
            it.providerId == provider.id && it.credentialId == credential.credentialId && it.modelId == model.id
        }
        val updatedRouteQuota = mergeRateLimitIntoQuotaState(
            previous = prevRouteQuota,
            providerId = provider.id,
            credentialId = credential.credentialId,
            modelId = model.id,
            rateLimit = rateLimit,
            succeeded = effectiveSucceeded,
            retryAfterUntilMs = retryAfterUntil,
            cooldownUntil = if (!effectiveSucceeded && effectiveScope == CooldownScope.ROUTE) now + delay else 0L,
            failureClass = classification?.failureClass,
            now = now,
        )
        quotaStates = quotaStates.filterNot {
            it.providerId == provider.id && it.credentialId == credential.credentialId && it.modelId == model.id
        } + updatedRouteQuota
    } else if (effectiveSucceeded) {
        // Clear any expired/active retry-after on route quota while preserving remaining counters if present.
        quotaStates = quotaStates.map { state ->
            if (state.providerId == provider.id && state.credentialId == credential.credentialId && state.modelId == model.id) {
                state.copy(retryAfterUntilMs = null, cooldownUntil = 0L, lastFailureClass = null, updatedAt = now)
            } else state
        }
    }

    // Only an explicitly credential-scoped failure (401/402, or a
    // classification that says so) persists a per-credential cooldown
    // (modelId == null) binding every route on that key. A 429 stays
    // route/model-scoped above: one model hitting its limit must not
    // cool down the whole credential and its sibling models.
    if (!effectiveSucceeded && effectiveScope == CooldownScope.CREDENTIAL) {
        val prevCredQuota = quotaStates.lastOrNull {
            it.providerId == provider.id && it.credentialId == credential.credentialId && it.modelId == null
        }
        val updatedCredQuota = mergeRateLimitIntoQuotaState(
            previous = prevCredQuota,
            providerId = provider.id,
            credentialId = credential.credentialId,
            modelId = null,
            rateLimit = rateLimit,
            succeeded = false,
            retryAfterUntilMs = retryAfterUntil,
            cooldownUntil = now + delay,
            failureClass = classification?.failureClass,
            now = now,
        )
        quotaStates = quotaStates.filterNot {
            it.providerId == provider.id && it.credentialId == credential.credentialId && it.modelId == null
        } + updatedCredQuota
    } else if (effectiveSucceeded) {
        quotaStates = quotaStates.map { state ->
            if (state.providerId == provider.id && state.credentialId == credential.credentialId && state.modelId == null) {
                state.copy(retryAfterUntilMs = null, cooldownUntil = 0L, lastFailureClass = null, updatedAt = now)
            } else state
        }
    }

    val catalogs = if (allCredentials.size == 1 && effectiveHttpStatus in setOf(401, 402)) {
        val previousCatalog = catalogState(provider)
        freeRouter.catalogs.filterNot { it.providerId == provider.id } + ProviderCatalogState(provider.id,
            providerCatalogFingerprint(provider), now, checkedAt = previousCatalog?.checkedAt ?: 0,
            status = if (effectiveHttpStatus == 401) ModelCheckStatus.AUTH_ERROR else ModelCheckStatus.QUOTA,
            httpStatus = effectiveHttpStatus, missingModelIds = previousCatalog?.missingModelIds.orEmpty(), modelCount = previousCatalog?.modelCount ?: 0)
    } else freeRouter.catalogs
    return copy(freeRouter = freeRouter.copy(
        catalogs = catalogs,
        quotaStates = quotaStates,
        routeTelemetry = updatedTelemetryList,
        routeHealth = freeRouter.routeHealth.filterNot {
            it.providerId == provider.id && it.modelId == model.id && it.credentialId == credential.credentialId
        } + next,
    ))
}

class RoutingObserver(private val store: SettingsStore) {
    internal suspend fun record(route: FreeRoute, observation: RouteObservation) {
        try { store.update { it.recordRouteObservation(route, observation) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* Statistics must never replay or fail an inference request. */ }
    }
}
