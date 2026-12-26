package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.SettingsStore
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderHttpException
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import kotlin.uuid.Uuid

internal const val POST_INFERENCE_QUIET_MS = 30_000L
internal const val MAX_STEADY_PROBES_PER_PROVIDER_PER_DAY = 4
internal const val MAX_STEADY_PROBES_TOTAL_PER_DAY = 12
internal const val MAX_ONBOARDING_PROBES_PER_PROVIDER = 4
internal const val MAX_ONBOARDING_PASSES_PER_PROVIDER = 2
internal const val PROBE_BUDGET_WINDOW_MS = 24L * 60L * 60L * 1_000L
private const val MAX_STORED_BUDGET_RECORDS = 64

/**
 * Shared coordinator between real inference (chat + OpenCode) and background probes.
 * Guarantees probes never run during real inference nor during the 30s quiet window after,
 * and shares immediate per-credential/per-route backoff signals across callers.
 */
class InferenceActivityLimiter(
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val nextLeaseId = AtomicLong(1L)
    private val activeLeases = ConcurrentHashMap.newKeySet<Long>()
    private val activeCount = AtomicInteger(0)
    private val lastInferenceEndedAtMs = AtomicLong(0L)

    private val globalProbeSemaphore = Semaphore(2)
    private val credentialSemaphores = ConcurrentHashMap<String, Semaphore>()
    private val routeBackoffUntil = ConcurrentHashMap<String, Long>()
    private val credentialBackoffUntil = ConcurrentHashMap<String, Long>()

    fun beginRealInference(): Long {
        val lease = nextLeaseId.getAndIncrement()
        if (activeLeases.add(lease)) {
            activeCount.incrementAndGet()
        }
        return lease
    }

    fun endRealInference(lease: Long) {
        if (activeLeases.remove(lease)) {
            activeCount.decrementAndGet()
            val endedAt = now()
            lastInferenceEndedAtMs.updateAndGet { prev -> maxOf(prev, endedAt) }
        }
    }

    suspend fun <T> withRealInference(block: suspend () -> T): T {
        val lease = beginRealInference()
        return try {
            block()
        } finally {
            endRealInference(lease)
        }
    }

    fun activeInferenceCount(): Int = activeCount.get().coerceAtLeast(0)

    fun lastInferenceEndedAt(): Long = lastInferenceEndedAtMs.get()

    fun isInferenceActiveOrCoolingDown(nowMs: Long = now()): Boolean {
        if (activeCount.get() > 0) return true
        val endedAt = lastInferenceEndedAtMs.get()
        return endedAt > 0L && nowMs - endedAt in 0L until POST_INFERENCE_QUIET_MS
    }

    fun remainingQuietMs(nowMs: Long = now()): Long {
        if (activeCount.get() > 0) return POST_INFERENCE_QUIET_MS
        val endedAt = lastInferenceEndedAtMs.get()
        if (endedAt <= 0L) return 0L
        return (POST_INFERENCE_QUIET_MS - (nowMs - endedAt)).coerceAtLeast(0L)
    }

    internal fun recordRouteBackoff(providerId: Uuid, credentialId: String, modelId: Uuid, untilMs: Long) {
        val key = "$providerId:$credentialId:$modelId"
        routeBackoffUntil.compute(key) { _, prev -> maxOf(prev ?: 0L, untilMs) }
    }

    internal fun recordCredentialBackoff(providerId: Uuid, credentialId: String, untilMs: Long) {
        val key = "$providerId:$credentialId"
        credentialBackoffUntil.compute(key) { _, prev -> maxOf(prev ?: 0L, untilMs) }
    }

    internal fun clearBackoff(providerId: Uuid, credentialId: String, modelId: Uuid) {
        routeBackoffUntil.remove("$providerId:$credentialId:$modelId")
        credentialBackoffUntil.remove("$providerId:$credentialId")
    }

    internal fun isInBackoff(
        providerId: Uuid,
        credentialId: String,
        modelId: Uuid,
        nowMs: Long = now(),
    ): Boolean {
        val credUntil = credentialBackoffUntil["$providerId:$credentialId"] ?: 0L
        if (credUntil > nowMs) return true
        val routeUntil = routeBackoffUntil["$providerId:$credentialId:$modelId"] ?: 0L
        return routeUntil > nowMs
    }

    internal fun recordFailureSignal(
        providerId: Uuid,
        credentialId: String,
        modelId: Uuid,
        classification: FailureClassification,
        nowMs: Long = now(),
    ) {
        val until = nowMs + classification.cooldownMs
        when {
            classification.cooldownScope == CooldownScope.CREDENTIAL ->
                recordCredentialBackoff(providerId, credentialId, until)
            classification.failureClass == FailureClass.RATE_LIMIT -> {
                recordRouteBackoff(providerId, credentialId, modelId, until)
                // Stop further background probes on the same rate-limited credential until Retry-After expires.
                recordCredentialBackoff(providerId, credentialId, until)
            }
            classification.cooldownScope == CooldownScope.ROUTE ->
                recordRouteBackoff(providerId, credentialId, modelId, until)
            else -> Unit
        }
    }

    internal suspend fun <T> withProbePermit(credentialId: String, block: suspend () -> T): T {
        val credSem = credentialSemaphores.computeIfAbsent(credentialId) { Semaphore(1) }
        return globalProbeSemaphore.withPermit {
            credSem.withPermit {
                block()
            }
        }
    }
}

/** Wraps direct (non-routed / pinned) provider calls so real inference holds a shared lease. */
internal class InferenceTrackingProvider<T : ProviderSetting>(
    private val delegate: Provider<T>,
    private val limiter: InferenceActivityLimiter,
) : Provider<T> by delegate {
    override suspend fun generateText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult = limiter.withRealInference {
        delegate.generateText(providerSetting, messages, params)
    }

    override suspend fun streamText(
        providerSetting: T,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> {
        val lease = limiter.beginRealInference()
        val upstream = try {
            delegate.streamText(providerSetting, messages, params)
        } catch (error: Throwable) {
            limiter.endRealInference(lease)
            throw error
        }
        return flow {
            try {
                upstream.collect { emit(it) }
            } finally {
                limiter.endRealInference(lease)
            }
        }
    }
}

/** Timestamped record of one probe execution (stores provider UUID + timestamp only, never secrets or content). */
@Serializable
data class ProbeBudgetRecord(
    val providerId: Uuid,
    val executedAt: Long,
    val onboarding: Boolean = false,
)

/** Rolling 24-hour probe budget state enforcing permanent and onboarding caps across restarts. */
@Serializable
data class ProbeBudgetState(
    val records: List<ProbeBudgetRecord> = emptyList(),
) {
    fun activeRecords(now: Long): List<ProbeBudgetRecord> =
        records.filter { now - it.executedAt in 0L until PROBE_BUDGET_WINDOW_MS }

    fun totalInWindow(now: Long): Int = activeRecords(now).size

    fun providerInWindow(providerId: Uuid, now: Long): Int =
        activeRecords(now).count { it.providerId == providerId }

    fun canSpendSteadyProbe(providerId: Uuid, now: Long): Boolean =
        providerInWindow(providerId, now) < MAX_STEADY_PROBES_PER_PROVIDER_PER_DAY &&
            totalInWindow(now) < MAX_STEADY_PROBES_TOTAL_PER_DAY

    fun canSpendOnboardingProbe(providerId: Uuid, onboardingUsedForProvider: Int, now: Long): Boolean =
        onboardingUsedForProvider < MAX_ONBOARDING_PROBES_PER_PROVIDER &&
            providerInWindow(providerId, now) < MAX_ONBOARDING_PROBES_PER_PROVIDER &&
            totalInWindow(now) < MAX_STEADY_PROBES_TOTAL_PER_DAY

    fun recordSpend(providerId: Uuid, now: Long, onboarding: Boolean = false): ProbeBudgetState {
        val fresh = activeRecords(now) + ProbeBudgetRecord(providerId, now, onboarding)
        return copy(records = fresh.takeLast(MAX_STORED_BUDGET_RECORDS))
    }
}

/**
 * Reserves known remaining quota for real user chat/OpenCode instead of burning it on probes.
 * Unknown quota (no headers seen yet) does not block.
 */
internal fun Settings.hasKnownQuotaReserveForProbe(
    provider: ProviderSetting,
    model: Model,
    now: Long = System.currentTimeMillis(),
): Boolean {
    val states = listOfNotNull(routeQuotaState(provider, model), credentialQuotaState(provider))
    for (state in states) {
        if (state.cooldownUntil > now) return false
        if (state.retryAfterUntilMs != null && state.retryAfterUntilMs > now) return false
        val requestsExpiry = state.resetRequestsAtMs ?: state.retryAfterUntilMs ?: (state.updatedAt + 60_000L)
        if (now < requestsExpiry && state.remainingRequests != null) {
            val reserveFloor = if (state.limitRequests != null && state.limitRequests > 0L) {
                maxOf(2L, (state.limitRequests * 0.25).toLong())
            } else {
                2L
            }
            if (state.remainingRequests <= reserveFloor) return false
        }
        val tokensExpiry = state.resetTokensAtMs ?: state.retryAfterUntilMs ?: (state.updatedAt + 60_000L)
        if (now < tokensExpiry && state.remainingTokens != null) {
            val tokenReserveFloor = if (state.limitTokens != null && state.limitTokens > 0L) {
                maxOf(1_000L, state.limitTokens / 4L)
            } else {
                1_000L
            }
            if (state.remainingTokens <= tokenReserveFloor) return false
        }
    }
    return true
}

internal enum class ProbePriority(val rank: Int) {
    MANUAL_EXPLICIT(0),
    ONBOARDING(1),
    RECOVERY(2),
    STEADY_STATE(3),
}

internal enum class ProbeSkipReason {
    PAUSED,
    INFERENCE_ACTIVE_OR_QUIET,
    BUDGET_EXHAUSTED,
    CONSENT_OR_PRICE_BLOCKED,
    CREDENTIAL_OR_ROUTE_COOLDOWN,
    QUOTA_RESERVE_LOW,
    PROVIDER_OR_MODEL_CHANGED,
    ALREADY_FRESH,
    ONBOARDING_TARGET_MET,
    NOT_PROBEABLE,
}

internal data class ProbeTask(
    val providerId: Uuid,
    val credentialId: String,
    val modelId: Uuid,
    val expectedFingerprint: String,
    val priority: ProbePriority,
    val force: Boolean = false,
    val allowNonFreeManual: Boolean = false,
    val includeToolProbe: Boolean? = null,
    internal val enqueuedOrder: Long = 0L,
)

internal data class ProbeExecutionReport(
    val executed: Int = 0,
    val passed: Int = 0,
    val skippedByReason: Map<ProbeSkipReason, Int> = emptyMap(),
    val callsByProvider: Map<Uuid, Int> = emptyMap(),
    val deferredCount: Int = 0,
)

internal interface ProbeSettingsRepository {
    suspend fun read(): Settings
    suspend fun update(transform: (Settings) -> Settings)
}

internal fun SettingsStore.asProbeSettingsRepository(): ProbeSettingsRepository = object : ProbeSettingsRepository {
    override suspend fun read(): Settings = awaitLoaded()
    override suspend fun update(transform: (Settings) -> Settings) {
        this@asProbeSettingsRepository.update(transform)
    }
}

/**
 * Single priority-queued probe scheduler enforcing:
 * - approved permanent budget (4 probes/provider/day, 12/day total) and bounded onboarding;
 * - shared inference limiter + 30s quiet window after real chat/OpenCode inference;
 * - known quota reserve preservation;
 * - pause/resume re-evaluation;
 * - fresh PROBE consent / confirmed zero-price recheck immediately before EVERY probe.
 */
internal class ProbeScheduler(
    private val settingsRepo: ProbeSettingsRepository,
    private val probe: ModelProbe,
    private val limiter: InferenceActivityLimiter,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) {
    constructor(
        store: SettingsStore,
        providerManager: ProviderManager,
        limiter: InferenceActivityLimiter,
        scope: CoroutineScope,
        now: () -> Long = System::currentTimeMillis,
    ) : this(
        settingsRepo = store.asProbeSettingsRepository(),
        probe = ModelProbe({ providerManager.getProviderByType(it) }, now = now),
        limiter = limiter,
        scope = scope,
        now = now,
    )

    private val queueLock = Any()
    private val sequence = AtomicLong(1L)
    private val queue = PriorityQueue<ProbeTask>(
        compareBy<ProbeTask> { it.priority.rank }.thenBy { it.enqueuedOrder },
    )
    private val drainMutex = Mutex()
    private var backgroundJob: Job? = null

    private val mutablePaused = MutableStateFlow(false)
    val paused = mutablePaused.asStateFlow()

    fun pendingCount(): Int = synchronized(queueLock) { queue.size }

    fun enqueue(task: ProbeTask) {
        synchronized(queueLock) {
            val existing = queue.firstOrNull {
                it.providerId == task.providerId &&
                    it.credentialId == task.credentialId &&
                    it.modelId == task.modelId
            }
            val ordered = task.copy(enqueuedOrder = sequence.getAndIncrement())
            if (existing != null) {
                if (ordered.priority.rank < existing.priority.rank || (ordered.force && !existing.force)) {
                    queue.remove(existing)
                    queue.add(ordered)
                }
            } else {
                queue.add(ordered)
            }
        }
    }

    fun enqueueAll(tasks: List<ProbeTask>) {
        tasks.forEach(::enqueue)
    }

    /** Enqueues eligible candidates for one provider into the single priority queue. */
    suspend fun enqueueProviderCandidates(
        providerId: Uuid,
        priority: ProbePriority,
        force: Boolean = false,
        limit: Int = if (priority == ProbePriority.ONBOARDING) MAX_ONBOARDING_PROBES_PER_PROVIDER else MAX_STEADY_PROBES_PER_PROVIDER_PER_DAY,
    ): Int {
        val settings = settingsRepo.read()
        val provider = settings.providers.firstOrNull { it.id == providerId } ?: return 0
        val currentNow = now()
        val requireAuto = priority == ProbePriority.STEADY_STATE || priority == ProbePriority.RECOVERY
        val models = settings.providerProbeCandidates(
            provider = provider,
            force = force,
            now = currentNow,
            requireAutomaticManagement = requireAuto,
            limit = limit,
        )
        var added = 0
        provider.resolvedCredentials().forEach { credential ->
            models.forEach { model ->
                if (settings.isConfirmedFreeProbe(credential.provider, model) ||
                    settings.hasConsentForCredential(provider, credential.credentialId, model, ConsentScope.PROBE)
                ) {
                    enqueue(
                        ProbeTask(
                            providerId = provider.id,
                            credentialId = credential.credentialId,
                            modelId = model.id,
                            expectedFingerprint = modelCheckFingerprint(credential.provider, model),
                            priority = priority,
                            force = force,
                        ),
                    )
                    added++
                }
            }
        }
        return added
    }

    suspend fun pauseReevaluation() {
        mutablePaused.value = true
        backgroundJob?.cancel()
        settingsRepo.update { latest ->
            latest.copy(freeRouter = latest.freeRouter.copy(probesPaused = true))
        }
    }

    suspend fun resumeReevaluation() {
        mutablePaused.value = false
        settingsRepo.update { latest ->
            latest.copy(freeRouter = latest.freeRouter.copy(probesPaused = false))
        }
    }

    fun scheduleDrain() {
        synchronized(queueLock) {
            if (backgroundJob?.isActive == true) return
            backgroundJob = scope.launch {
                drainOnce()
            }
        }
    }

    /**
     * Drains all currently queued tasks in strict priority order.
     * Tasks blocked temporarily by PAUSED or INFERENCE_ACTIVE_OR_QUIET are deferred back into the queue
     * so they execute automatically once resumed or after the 30s post-inference quiet window.
     */
    suspend fun drainOnce(
        onItemFinished: ((ProbeTask, ModelCheck?, ProbeSkipReason?) -> Unit)? = null,
    ): ProbeExecutionReport = drainMutex.withLock {
        var executed = 0
        var passed = 0
        val skipped = mutableMapOf<ProbeSkipReason, Int>()
        val callsByProvider = mutableMapOf<Uuid, Int>()
        val onboardingUsedByProvider = mutableMapOf<Uuid, Int>()
        val onboardingPassedByProvider = mutableMapOf<Uuid, Int>()
        val deferred = mutableListOf<ProbeTask>()

        fun recordSkip(task: ProbeTask, reason: ProbeSkipReason) {
            skipped[reason] = (skipped[reason] ?: 0) + 1
            onItemFinished?.invoke(task, null, reason)
        }

        while (true) {
            currentCoroutineContext().ensureActive()
            val task = synchronized(queueLock) { queue.poll() } ?: break
            val isManual = task.priority == ProbePriority.MANUAL_EXPLICIT
            val currentNow = now()
            val latest = settingsRepo.read()

            if (!isManual && (mutablePaused.value || latest.freeRouter.probesPaused)) {
                deferred += task
                recordSkip(task, ProbeSkipReason.PAUSED)
                continue
            }

            if (!isManual && limiter.isInferenceActiveOrCoolingDown(currentNow)) {
                deferred += task
                recordSkip(task, ProbeSkipReason.INFERENCE_ACTIVE_OR_QUIET)
                continue
            }

            val currentProvider = latest.providers.firstOrNull { it.id == task.providerId }
            val currentCredential = currentProvider?.resolvedCredentials()
                ?.firstOrNull { it.credentialId == task.credentialId }
            val currentModel = currentProvider?.models?.firstOrNull { it.id == task.modelId }
            if (currentProvider == null || currentCredential == null || currentModel == null ||
                modelCheckFingerprint(currentCredential.provider, currentModel) != task.expectedFingerprint
            ) {
                recordSkip(task, ProbeSkipReason.PROVIDER_OR_MODEL_CHANGED)
                continue
            }

            if (!canProbeModel(currentCredential.provider, currentModel) ||
                (!isManual && currentModel.id in latest.freeRouter.excludedModelIds)
            ) {
                recordSkip(task, ProbeSkipReason.NOT_PROBEABLE)
                continue
            }

            // Recheck exact per-credential PROBE consent / confirmed zero-price immediately before execution.
            val manualPaidAllowed = isManual && task.allowNonFreeManual
            val policyAllowed = manualPaidAllowed || (
                isAutomaticRouteCandidate(currentCredential.provider, currentModel) &&
                    (latest.isConfirmedFreeProbe(currentCredential.provider, currentModel) ||
                        latest.hasConsentForCredential(currentProvider, currentCredential.credentialId, currentModel, ConsentScope.PROBE))
                )
            if (!policyAllowed) {
                recordSkip(task, ProbeSkipReason.CONSENT_OR_PRICE_BLOCKED)
                continue
            }

            if (!isManual) {
                if (task.priority == ProbePriority.STEADY_STATE && !latest.freeRouter.automaticManagement) {
                    recordSkip(task, ProbeSkipReason.PAUSED)
                    continue
                }
                if (!latest.catalogAllows(currentProvider, currentModel) ||
                    !latest.providerReady(currentProvider, currentNow) ||
                    latest.isCredentialInCooldown(currentCredential.provider, currentNow) ||
                    latest.effectiveRouteCooldownUntil(currentCredential.provider, currentModel) > currentNow ||
                    limiter.isInBackoff(currentProvider.id, currentCredential.credentialId, currentModel.id, currentNow)
                ) {
                    recordSkip(task, ProbeSkipReason.CREDENTIAL_OR_ROUTE_COOLDOWN)
                    continue
                }
                if (!latest.hasKnownQuotaReserveForProbe(currentCredential.provider, currentModel, currentNow)) {
                    recordSkip(task, ProbeSkipReason.QUOTA_RESERVE_LOW)
                    continue
                }
                val alreadyFresh = !task.force && latest.modelCheck(currentCredential.provider, currentModel)?.let {
                    it.status == ModelCheckStatus.OK && currentNow - it.checkedAt < CHECK_VALIDITY_MS
                } == true
                if (alreadyFresh) {
                    recordSkip(task, ProbeSkipReason.ALREADY_FRESH)
                    continue
                }
                if (task.priority == ProbePriority.ONBOARDING) {
                    if ((onboardingPassedByProvider[currentProvider.id] ?: 0) >= MAX_ONBOARDING_PASSES_PER_PROVIDER) {
                        recordSkip(task, ProbeSkipReason.ONBOARDING_TARGET_MET)
                        continue
                    }
                    val used = onboardingUsedByProvider[currentProvider.id] ?: 0
                    if (!latest.freeRouter.probeBudget.canSpendOnboardingProbe(currentProvider.id, used, currentNow)) {
                        recordSkip(task, ProbeSkipReason.BUDGET_EXHAUSTED)
                        continue
                    }
                } else {
                    if (!latest.freeRouter.probeBudget.canSpendSteadyProbe(currentProvider.id, currentNow)) {
                        recordSkip(task, ProbeSkipReason.BUDGET_EXHAUSTED)
                        continue
                    }
                }
            }

            val check = limiter.withProbePermit(currentCredential.credentialId) {
                // Final recheck after acquiring permit in case real inference started or settings changed.
                val recheckNow = now()
                val freshSettings = settingsRepo.read()
                if (!isManual && (mutablePaused.value || freshSettings.freeRouter.probesPaused)) {
                    deferred += task
                    recordSkip(task, ProbeSkipReason.PAUSED)
                    return@withProbePermit null
                }
                if (!isManual && limiter.isInferenceActiveOrCoolingDown(recheckNow)) {
                    deferred += task
                    recordSkip(task, ProbeSkipReason.INFERENCE_ACTIVE_OR_QUIET)
                    return@withProbePermit null
                }
                val freshProvider = freshSettings.providers.firstOrNull { it.id == task.providerId }
                val freshCred = freshProvider?.resolvedCredentials()?.firstOrNull { it.credentialId == task.credentialId }
                val freshModel = freshProvider?.models?.firstOrNull { it.id == task.modelId }
                val stillAllowed = freshProvider != null && freshCred != null && freshModel != null &&
                    modelCheckFingerprint(freshCred.provider, freshModel) == task.expectedFingerprint &&
                    (manualPaidAllowed || (
                        isAutomaticRouteCandidate(freshCred.provider, freshModel) &&
                            (freshSettings.isConfirmedFreeProbe(freshCred.provider, freshModel) ||
                                freshSettings.hasConsentForCredential(freshProvider, freshCred.credentialId, freshModel, ConsentScope.PROBE))
                        ))
                if (!stillAllowed) {
                    recordSkip(task, ProbeSkipReason.CONSENT_OR_PRICE_BLOCKED)
                    return@withProbePermit null
                }
                val includeTools = task.includeToolProbe ?: isProgrammingRouteAllowed(freshCred.provider, freshModel)
                probe.check(freshCred.provider, freshModel, includeToolProbe = includeTools)
            } ?: continue

            currentCoroutineContext().ensureActive()
            executed++
            callsByProvider[currentProvider.id] = (callsByProvider[currentProvider.id] ?: 0) + 1
            if (task.priority == ProbePriority.ONBOARDING) {
                onboardingUsedByProvider[currentProvider.id] = (onboardingUsedByProvider[currentProvider.id] ?: 0) + 1
                if (check.status == ModelCheckStatus.OK) {
                    onboardingPassedByProvider[currentProvider.id] = (onboardingPassedByProvider[currentProvider.id] ?: 0) + 1
                }
            }
            if (check.status == ModelCheckStatus.OK) {
                passed++
                limiter.clearBackoff(currentProvider.id, currentCredential.credentialId, currentModel.id)
            } else {
                probeObservationOrNull(check)?.let { obs ->
                    val classification = classifyRoutingFailure(
                        httpStatus = obs.httpStatus,
                        semanticFailure = obs.failureClass,
                        retryAfterMs = obs.retryAfterMs,
                        rateLimit = obs.responseMetadata?.rateLimit,
                    )
                    limiter.recordFailureSignal(
                        providerId = currentProvider.id,
                        credentialId = currentCredential.credentialId,
                        modelId = currentModel.id,
                        classification = classification,
                        nowMs = check.checkedAt,
                    )
                }
            }

            settingsRepo.update { current ->
                var updated = current.recordModelCheck(check)
                if (!isManual) {
                    updated = updated.copy(
                        freeRouter = updated.freeRouter.copy(
                            probeBudget = updated.freeRouter.probeBudget.recordSpend(
                                providerId = currentProvider.id,
                                now = check.checkedAt,
                                onboarding = task.priority == ProbePriority.ONBOARDING,
                            ),
                        ),
                    )
                }
                val p = updated.providers.firstOrNull { it.id == currentProvider.id }
                val m = p?.models?.firstOrNull { it.id == currentModel.id }
                if (p != null && m != null &&
                    updated.modelCheck(currentCredential.provider, m)?.checkedAt == check.checkedAt
                ) {
                    probeObservationOrNull(check)?.let { observation ->
                        updated = updated.recordRouteObservation(
                            FreeRoute(currentCredential.provider, m, credentialId = currentCredential.credentialId),
                            observation,
                            now = check.checkedAt,
                        )
                    }
                }
                if (p != null && m != null && m.id !in updated.freeRouter.excludedModelIds &&
                    (updated.freeRouter.automaticManagement || task.priority == ProbePriority.ONBOARDING) &&
                    updated.modelCheck(currentCredential.provider, m)?.status == ModelCheckStatus.OK &&
                    (updated.isConfirmedFreeProbe(currentCredential.provider, m) ||
                        updated.hasChatConsent(currentCredential.provider, m))
                ) {
                    updated = updated.copy(
                        freeRouter = updated.freeRouter.copy(
                            enabled = updated.freeRouter.enabled || updated.freeRouter.automaticManagement,
                            approvedModelIds = (updated.freeRouter.approvedModelIds + m.id).distinct(),
                        ),
                    )
                }
                updated
            }

            onItemFinished?.invoke(task, check, null)
        }

        if (deferred.isNotEmpty()) {
            synchronized(queueLock) {
                deferred.forEach { queue.add(it) }
            }
        }

        ProbeExecutionReport(
            executed = executed,
            passed = passed,
            skippedByReason = skipped,
            callsByProvider = callsByProvider,
            deferredCount = deferred.size,
        )
    }
}
