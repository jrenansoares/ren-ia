package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.SettingsStore
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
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
                // A 429 pauses only the route that took it, in memory and
                // persisted alike — the same rule as chat. Rate limits are
                // commonly per-model; sibling models on the same credential
                // stay probeable. Only key evidence (AUTH/BILLING, scope
                // CREDENTIAL above) pauses the whole credential.
                recordRouteBackoff(providerId, credentialId, modelId, until)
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

/**
 * Notified for every task a drain finishes or defers, whoever drained it.
 * Deferred tasks report [ProbeSkipReason.PAUSED] or
 * [ProbeSkipReason.INFERENCE_ACTIVE_OR_QUIET] and stay queued; they are
 * notified again when a later drain actually finishes them. Owners of a
 * batch (ModelCheckManager) track completion through this instead of a
 * single drainOnce callback, which a deferred batch would outlive.
 */
internal typealias ProbeItemFinishedListener =
    (ProbeTask, ModelCheck?, ProbeSkipReason?) -> Unit

/** Identity of a queued probe: provider, credential and model. */
internal typealias ProbeTaskKey = Triple<Uuid, String, Uuid>

internal fun ProbeTask.key(): ProbeTaskKey = Triple(providerId, credentialId, modelId)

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
 * - fresh chat-trust / confirmed zero-price recheck immediately before EVERY probe.
 */
internal class ProbeScheduler(
    private val settingsRepo: ProbeSettingsRepository,
    private val probe: ModelProbe,
    private val limiter: InferenceActivityLimiter,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    // Background drain never runs on the caller's (Main) dispatcher:
    // settings reads/normalization over thousands of models ANR there.
    // Injectable so tests can drive the drain on virtual time.
    private val drainDispatcher: CoroutineDispatcher = Dispatchers.Default,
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
    private val taskComparator =
        compareBy<ProbeTask> { it.priority.rank }.thenBy { it.enqueuedOrder }
    private val queue = PriorityQueue<ProbeTask>(taskComparator)
    private val drainMutex = Mutex()
    private var backgroundJob: Job? = null
    private val itemFinishedListeners = mutableListOf<ProbeItemFinishedListener>()

    fun addItemFinishedListener(listener: ProbeItemFinishedListener) {
        synchronized(itemFinishedListeners) { itemFinishedListeners += listener }
    }

    fun removeItemFinishedListener(listener: ProbeItemFinishedListener) {
        synchronized(itemFinishedListeners) { itemFinishedListeners -= listener }
    }

    private fun notifyItemFinished(
        task: ProbeTask,
        check: ModelCheck?,
        skipReason: ProbeSkipReason?,
        onItemFinished: ProbeItemFinishedListener?,
    ) {
        // A broken listener must never abort the drain or lose queued tasks.
        runCatching { onItemFinished?.invoke(task, check, skipReason) }
        val listeners = synchronized(itemFinishedListeners) { itemFinishedListeners.toList() }
        listeners.forEach { listener ->
            runCatching { listener(task, check, skipReason) }
        }
    }

    private val mutablePaused = MutableStateFlow(false)
    val paused = mutablePaused.asStateFlow()

    fun pendingCount(): Int = synchronized(queueLock) { queue.size }

    /**
     * Enqueues [task], deduping by key against an already-queued task.
     * Returns the task that is actually queued afterwards, which may be the
     * pre-existing one (e.g. a MANUAL task the caller's ONBOARDING enqueue
     * deduped into) so callers can account for it instead of assuming
     * their own task is the one that will run.
     */
    fun enqueue(task: ProbeTask): ProbeTask = synchronized(queueLock) {
        val existing = queue.firstOrNull { it.key() == task.key() }
        val ordered = task.copy(enqueuedOrder = sequence.getAndIncrement())
        when {
            existing == null -> {
                queue.add(ordered)
                ordered
            }
            ordered.priority.rank < existing.priority.rank ||
                (ordered.force && !existing.force) -> {
                queue.remove(existing)
                queue.add(ordered)
                ordered
            }
            else -> existing
        }
    }

    fun enqueueAll(tasks: List<ProbeTask>): List<ProbeTask> = tasks.map(::enqueue)

    /** Enqueues eligible candidates for one provider into the single priority queue. */
    suspend fun enqueueProviderCandidates(
        providerId: Uuid,
        priority: ProbePriority,
        force: Boolean = false,
        limit: Int = if (priority == ProbePriority.ONBOARDING) MAX_ONBOARDING_PROBES_PER_PROVIDER else MAX_STEADY_PROBES_PER_PROVIDER_PER_DAY,
    ): Int {
        val settings = settingsRepo.read()
        // Boot/background probes wait for the migration notice to be seen.
        if ((priority == ProbePriority.STEADY_STATE || priority == ProbePriority.RECOVERY) &&
            settings.freeRouter.providerTrustNoticePending
        ) {
            return 0
        }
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
                    settings.isChatTrustSufficientForModel(provider, credential.credentialId, model)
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
        // Tasks deferred by the pause only run if a drain is scheduled;
        // do not rely on every caller remembering to schedule one.
        scheduleDrain()
    }

    fun scheduleDrain() {
        synchronized(queueLock) {
            if (backgroundJob?.isActive == true) return
            backgroundJob = scope.launch(drainDispatcher) {
                // Deferred tasks (quiet window / inference active) must
                // actually run once the window passes, not sit in the queue
                // until some unrelated drain. Pause stops the loop;
                // resumeReevaluation schedules a fresh drain.
                while (true) {
                    val report = drainOnce()
                    // Keep going while anything is queued: tasks enqueued
                    // mid-drain (deferredCount == 0 for this round) still
                    // need a drain, and deferred tasks need the next one
                    // after the quiet window.
                    if (pendingCount() == 0) break
                    val drainSettings = settingsRepo.read()
                    if (mutablePaused.value || drainSettings.freeRouter.probesPaused) break
                    // Deferred only by the pending migration notice: stop
                    // instead of spinning until the user dismisses it; the
                    // next catalog start re-enqueues/drains.
                    if (drainSettings.freeRouter.providerTrustNoticePending) break
                    if (report.deferredCount > 0) {
                        delay(
                            limiter.remainingQuietMs(now())
                                .coerceIn(250L, POST_INFERENCE_QUIET_MS),
                        )
                    }
                }
            }
        }
    }

    /**
     * Drains queued tasks in strict priority order.
     * Tasks blocked temporarily by PAUSED or INFERENCE_ACTIVE_OR_QUIET are deferred back into the queue
     * so they execute automatically once resumed or after the 30s post-inference quiet window.
     *
     * [onlyTaskKeys] restricts the drain to those tasks (matched by key, so
     * an enqueue deduped against an already-queued task still counts as the
     * caller's task); everything else stays queued for its owner. The
     * RenManager tool uses this so a turn never executes queued MANUAL
     * tasks (which bypass the quiet window) mid-inference.
     *
     * [tryLockOnly] never waits for a drain already in progress: it returns
     * immediately with every requested task counted as deferred (queued or
     * in flight in the other drain), so a caller inside an inference turn
     * is never blocked behind someone else's drain.
     */
    suspend fun drainOnce(
        onlyTaskKeys: Set<ProbeTaskKey>? = null,
        tryLockOnly: Boolean = false,
        // Last so existing trailing-lambda call sites keep compiling.
        onItemFinished: ProbeItemFinishedListener? = null,
    ): ProbeExecutionReport {
        if (tryLockOnly) {
            if (!drainMutex.tryLock()) {
                return ProbeExecutionReport(
                    deferredCount = onlyTaskKeys?.size ?: pendingCount(),
                )
            }
            return try {
                drainLocked(onItemFinished, onlyTaskKeys)
            } finally {
                drainMutex.unlock()
            }
        }
        return drainMutex.withLock { drainLocked(onItemFinished, onlyTaskKeys) }
    }

    private suspend fun drainLocked(
        onItemFinished: ProbeItemFinishedListener?,
        onlyTaskKeys: Set<ProbeTaskKey>?,
    ): ProbeExecutionReport {
        var executed = 0
        var passed = 0
        val skipped = mutableMapOf<ProbeSkipReason, Int>()
        val callsByProvider = mutableMapOf<Uuid, Int>()
        val onboardingUsedByProvider = mutableMapOf<Uuid, Int>()
        val onboardingPassedByProvider = mutableMapOf<Uuid, Int>()
        val deferred = mutableListOf<ProbeTask>()

        fun recordSkip(task: ProbeTask, reason: ProbeSkipReason) {
            skipped[reason] = (skipped[reason] ?: 0) + 1
            notifyItemFinished(task, null, reason, onItemFinished)
        }

        // Deferred tasks are requeued in the finally below even when the
        // drain throws (gate/settings failure, cancellation): an exception
        // mid-round must never silently drop tasks deferred earlier in it.
        try {
        while (true) {
            currentCoroutineContext().ensureActive()
            val task = synchronized(queueLock) {
                if (onlyTaskKeys == null) {
                    queue.poll()
                } else {
                    queue.filter { it.key() in onlyTaskKeys }
                        .minWithOrNull(taskComparator)
                        ?.also { queue.remove(it) }
                }
            } ?: break
            val isManual = task.priority == ProbePriority.MANUAL_EXPLICIT
            val currentNow = now()
            val latest = settingsRepo.read()

            if (!isManual && (mutablePaused.value || latest.freeRouter.probesPaused)) {
                deferred += task
                recordSkip(task, ProbeSkipReason.PAUSED)
                continue
            }

            // Boot/background probes wait for the migration notice: they
            // stay queued (deferred), never spend before the user has seen
            // it. Manual/onboarding are the user's own explicit action.
            if ((task.priority == ProbePriority.STEADY_STATE ||
                    task.priority == ProbePriority.RECOVERY) &&
                latest.freeRouter.providerTrustNoticePending
            ) {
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

            // Recheck exact per-credential chat trust / confirmed zero-price immediately before execution.
            // The keyless switch binds queued probes too: turning starters
            // off after enqueue must stop the probe before any contact.
            val manualPaidAllowed = isManual && task.allowNonFreeManual
            val policyAllowed = latest.keylessStartersAllowed(currentCredential.provider) &&
                (manualPaidAllowed || (
                    isAutomaticRouteCandidate(currentCredential.provider, currentModel) &&
                        (latest.isConfirmedFreeProbe(currentCredential.provider, currentModel) ||
                            latest.isChatTrustSufficientForModel(currentProvider, currentCredential.credentialId, currentModel))
                    ))
            if (!policyAllowed) {
                recordSkip(task, ProbeSkipReason.CONSENT_OR_PRICE_BLOCKED)
                continue
            }

            if (!isManual && task.priority == ProbePriority.STEADY_STATE &&
                !latest.freeRouter.automaticManagement
            ) {
                recordSkip(task, ProbeSkipReason.PAUSED)
                continue
            }
            if (!isManual && (!latest.catalogAllows(currentProvider, currentModel) ||
                    !latest.providerReady(currentProvider, currentNow))
            ) {
                recordSkip(task, ProbeSkipReason.CREDENTIAL_OR_ROUTE_COOLDOWN)
                continue
            }
            // Cooldown binds every priority, manual included: an explicit
            // click never re-hammers a route that just returned 429 (or a
            // credential that just returned 401). (Catalog readiness stays
            // background-only so fixing a
            // key can be rechecked manually at once; the new credential has
            // a different id and no cooldown of its own.)
            if (latest.isCredentialInCooldown(currentCredential.provider, currentNow) ||
                latest.effectiveRouteCooldownUntil(currentCredential.provider, currentModel) > currentNow ||
                limiter.isInBackoff(currentProvider.id, currentCredential.credentialId, currentModel.id, currentNow)
            ) {
                recordSkip(task, ProbeSkipReason.CREDENTIAL_OR_ROUTE_COOLDOWN)
                continue
            }
            if (!isManual && !latest.hasKnownQuotaReserveForProbe(currentCredential.provider, currentModel, currentNow)) {
                recordSkip(task, ProbeSkipReason.QUOTA_RESERVE_LOW)
                continue
            }
            val alreadyFresh = !isManual && !task.force &&
                latest.modelCheck(currentCredential.provider, currentModel)
                    ?.hasFreshOkCheck(currentNow) == true
            if (alreadyFresh) {
                recordSkip(task, ProbeSkipReason.ALREADY_FRESH)
                continue
            }
            if (task.priority == ProbePriority.ONBOARDING &&
                (onboardingPassedByProvider[currentProvider.id] ?: 0) >= MAX_ONBOARDING_PASSES_PER_PROVIDER
            ) {
                recordSkip(task, ProbeSkipReason.ONBOARDING_TARGET_MET)
                continue
            }
            // Budget binds every priority, manual included. This is only the
            // early skip; the binding reservation happens per HTTP call in
            // the beforeCall gate below, persisted before each call.
            val budgetPrecheck = if (task.priority == ProbePriority.ONBOARDING) {
                latest.freeRouter.probeBudget.canSpendOnboardingProbe(
                    currentProvider.id,
                    onboardingUsedByProvider[currentProvider.id] ?: 0,
                    currentNow,
                )
            } else {
                latest.freeRouter.probeBudget.canSpendSteadyProbe(currentProvider.id, currentNow)
            }
            if (!budgetPrecheck) {
                recordSkip(task, ProbeSkipReason.BUDGET_EXHAUSTED)
                continue
            }

            var reservedCalls = 0
            var gateDenial: ProbeSkipReason? = null
            val check = limiter.withProbePermit(currentCredential.credentialId) {
                // Final recheck after acquiring permit in case real inference started or settings changed.
                val recheckNow = now()
                val freshSettings = settingsRepo.read()
                if (!isManual && (mutablePaused.value || freshSettings.freeRouter.probesPaused)) {
                    deferred += task
                    recordSkip(task, ProbeSkipReason.PAUSED)
                    return@withProbePermit null
                }
                if ((task.priority == ProbePriority.STEADY_STATE ||
                        task.priority == ProbePriority.RECOVERY) &&
                    freshSettings.freeRouter.providerTrustNoticePending
                ) {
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
                    canProbeModel(freshCred.provider, freshModel) &&
                    freshSettings.keylessStartersAllowed(freshCred.provider) &&
                    modelCheckFingerprint(freshCred.provider, freshModel) == task.expectedFingerprint &&
                    (manualPaidAllowed || (
                        isAutomaticRouteCandidate(freshCred.provider, freshModel) &&
                            (freshSettings.isConfirmedFreeProbe(freshCred.provider, freshModel) ||
                                freshSettings.isChatTrustSufficientForModel(freshProvider, freshCred.credentialId, freshModel))
                        ))
                if (!stillAllowed) {
                    recordSkip(task, ProbeSkipReason.CONSENT_OR_PRICE_BLOCKED)
                    return@withProbePermit null
                }
                // Tool/agent probe is a Programming capability check: the
                // structural gate alone never suffices, exact per-credential
                // Programming trust is required on top of chat policy.
                val includeTools = (task.includeToolProbe ?: true) &&
                    isProgrammingRouteAllowed(freshCred.provider, freshModel) &&
                    freshSettings.hasProgrammingTrustForCredential(
                        freshProvider, freshCred.credentialId,
                    )
                probe.check(
                    freshCred.provider,
                    freshModel,
                    includeToolProbe = includeTools,
                    beforeCall = { stage ->
                        // Binding per-call reservation: recheck policy (and
                        // Programming trust for tool stages) against the
                        // latest settings and persist the budget spend
                        // BEFORE the HTTP call, so process death mid-call
                        // cannot erase the count. Every stage counts:
                        // 4/provider/day and 12/day are HTTP-call caps.
                        val gateNow = now()
                        var reserved = false
                        var denial: ProbeSkipReason? = null
                        settingsRepo.update { current ->
                            val gateProvider = current.providers.firstOrNull { it.id == task.providerId }
                            val gateCred = gateProvider?.resolvedCredentials()
                                ?.firstOrNull { it.credentialId == task.credentialId }
                            val gateModel = gateProvider?.models?.firstOrNull { it.id == task.modelId }
                            val gateAllowed = gateProvider != null && gateCred != null && gateModel != null &&
                                canProbeModel(gateCred.provider, gateModel) &&
                                current.keylessStartersAllowed(gateCred.provider) &&
                                modelCheckFingerprint(gateCred.provider, gateModel) == task.expectedFingerprint &&
                                (manualPaidAllowed || (
                                    isAutomaticRouteCandidate(gateCred.provider, gateModel) &&
                                        (current.isConfirmedFreeProbe(gateCred.provider, gateModel) ||
                                            current.isChatTrustSufficientForModel(
                                                gateProvider, gateCred.credentialId, gateModel,
                                            ))
                                    )) &&
                                (stage == ProbeCallStage.CHAT || current.hasProgrammingTrustForCredential(
                                    gateProvider, gateCred.credentialId,
                                ))
                            // Quiet window is rechecked immediately before
                            // EVERY call, not only at task start: if real
                            // inference (chat, OpenCode or an auxiliary
                            // lease) began while an earlier stage was in
                            // flight, the probe cedes before its next call
                            // instead of overlapping it. Manual explicit
                            // checks keep their existing bypass.
                            if (!isManual && (mutablePaused.value || current.freeRouter.probesPaused ||
                                    ((task.priority == ProbePriority.STEADY_STATE ||
                                        task.priority == ProbePriority.RECOVERY) &&
                                        current.freeRouter.providerTrustNoticePending))
                            ) {
                                denial = ProbeSkipReason.PAUSED
                                current
                            } else if (!isManual && limiter.isInferenceActiveOrCoolingDown(gateNow)) {
                                denial = ProbeSkipReason.INFERENCE_ACTIVE_OR_QUIET
                                current
                            } else if (!gateAllowed) {
                                denial = ProbeSkipReason.CONSENT_OR_PRICE_BLOCKED
                                current
                            } else {
                                val budget = current.freeRouter.probeBudget
                                val canSpend = if (task.priority == ProbePriority.ONBOARDING) {
                                    budget.canSpendOnboardingProbe(
                                        currentProvider.id,
                                        onboardingUsedByProvider[currentProvider.id] ?: 0,
                                        gateNow,
                                    )
                                } else {
                                    budget.canSpendSteadyProbe(currentProvider.id, gateNow)
                                }
                                if (!canSpend) {
                                    denial = ProbeSkipReason.BUDGET_EXHAUSTED
                                    current
                                } else {
                                    reserved = true
                                    current.copy(
                                        freeRouter = current.freeRouter.copy(
                                            probeBudget = budget.recordSpend(
                                                providerId = currentProvider.id,
                                                now = gateNow,
                                                onboarding = task.priority == ProbePriority.ONBOARDING,
                                            ),
                                        ),
                                    )
                                }
                            }
                        }
                        if (reserved) {
                            reservedCalls++
                            callsByProvider[currentProvider.id] =
                                (callsByProvider[currentProvider.id] ?: 0) + 1
                            if (task.priority == ProbePriority.ONBOARDING) {
                                onboardingUsedByProvider[currentProvider.id] =
                                    (onboardingUsedByProvider[currentProvider.id] ?: 0) + 1
                            }
                        } else {
                            gateDenial = denial
                        }
                        reserved
                    },
                )
            } ?: continue

            if (reservedCalls == 0) {
                // Chat stage never reached the network (gate denied it):
                // discard the placeholder check, record nothing. Pause and
                // quiet-window denials defer the task for a later drain.
                val denial = gateDenial ?: ProbeSkipReason.NOT_PROBEABLE
                if (denial == ProbeSkipReason.PAUSED ||
                    denial == ProbeSkipReason.INFERENCE_ACTIVE_OR_QUIET
                ) {
                    deferred += task
                }
                recordSkip(task, denial)
                continue
            }

            currentCoroutineContext().ensureActive()
            executed++
            // Chat OK keeps chat eligibility in the recorded check, but a
            // tool-stage 401/402/429 is not a pass: it must not count toward
            // the onboarding target (the healthy sibling credential still
            // gets its turn) nor toward the report's passed count.
            val cleanPass = check.status == ModelCheckStatus.OK &&
                check.toolAuthOrQuotaFailure() == null
            if (task.priority == ProbePriority.ONBOARDING && cleanPass) {
                onboardingPassedByProvider[currentProvider.id] =
                    (onboardingPassedByProvider[currentProvider.id] ?: 0) + 1
            }
            if (cleanPass) {
                passed++
            }
            // Backoff clears only on a genuinely successful observation: a
            // chat-OK check whose tool stage returned 401/429 produces a
            // failure observation and records the credential backoff.
            val probeObservation = probeObservationOrNull(check)
            if (probeObservation?.succeeded == true) {
                limiter.clearBackoff(currentProvider.id, currentCredential.credentialId, currentModel.id)
            } else {
                probeObservation?.let { obs ->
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

            // Budget was already spent per HTTP call in the beforeCall gate,
            // before each call; nothing is recorded post-hoc here.
            settingsRepo.update { current ->
                var updated = current.recordModelCheck(check)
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
                // Modelos v2: a probe only records health/cooldown. Pool
                // membership comes from catalog + trust, never from passing
                // a check, so there is no approval to write here.
                updated
            }

            notifyItemFinished(task, check, null, onItemFinished)
        }
        } finally {
            if (deferred.isNotEmpty()) {
                synchronized(queueLock) {
                    deferred.forEach { queue.add(it) }
                }
            }
        }

        return ProbeExecutionReport(
            executed = executed,
            passed = passed,
            skippedByReason = skipped,
            callsByProvider = callsByProvider,
            deferredCount = deferred.size,
        )
    }
}
