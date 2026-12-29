package br.com.projetoia.app.data.ai

import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withPermit
import me.rerere.ai.provider.ProviderManager
import br.com.projetoia.app.data.datastore.SettingsStore
import kotlin.uuid.Uuid

internal data class ModelCheckProgress(
    val running: Boolean = false,
    val total: Int = 0,
    val completed: Int = 0,
    val passed: Int = 0,
    val skipped: Int = 0,
    val activeModelIds: Set<Uuid> = emptySet(),
    val failedToSave: Boolean = false,
)

/**
 * An explicit single-model manual check is the user pressing "test this
 * now": it drains even while background probes are paused (the scheduler
 * already exempts MANUAL_EXPLICIT from its pause gates). Without this the
 * manager never scheduled a drain and running/pendingKeys stuck forever.
 * Batch checks keep respecting the pause.
 */
internal fun shouldScheduleModelCheckDrain(
    isSingleManual: Boolean,
    schedulerPaused: Boolean,
    probesPaused: Boolean,
): Boolean = isSingleManual || (!schedulerPaused && !probesPaused)

/** Manual/diagnostic model checks sharing the single ProbeScheduler priority queue and limiter. */
internal class ModelCheckManager(
    private val store: SettingsStore,
    private val scope: CoroutineScope,
    private val probeScheduler: ProbeScheduler,
) {
    constructor(
        store: SettingsStore,
        manager: ProviderManager,
        scope: CoroutineScope,
        probeScheduler: ProbeScheduler = ProbeScheduler(store, manager, InferenceActivityLimiter(), scope),
    ) : this(store, scope, probeScheduler)

    private val mutableProgress = MutableStateFlow(ModelCheckProgress())
    val progress = mutableProgress.asStateFlow()
    private var job: Job? = null

    @Synchronized
    fun start(
        providerId: Uuid? = null,
        modelId: Uuid? = null,
        confirmedFreeOnly: Boolean = true,
        includeAuthorized: Boolean = false,
    ) {
        if (job?.isActive == true || mutableProgress.value.running) return
        val isSingleManual = modelId != null
        // Claim running synchronously so a second tap cannot double-start,
        // but scan routes and compute fingerprints off the caller's (main)
        // thread: over a big upgrade that walk is thousands of models.
        mutableProgress.value = ModelCheckProgress(running = true)
        job = scope.launch {
            var listener: ProbeItemFinishedListener? = null
            try {
                val tasks = withContext(Dispatchers.Default) {
                    val snapshot = store.settingsFlow.value
                    val routes = snapshot.providers.filter { providerId == null || it.id == providerId }.flatMap { provider ->
                        provider.resolvedCredentials().flatMap { credential ->
                            provider.models.filter { model ->
                                val allowedByPolicy = !confirmedFreeOnly ||
                                    snapshot.isConfirmedFreeProbe(credential.provider, model) ||
                                    (includeAuthorized && snapshot.isChatTrustSufficientForModel(
                                        provider, credential.credentialId, model,
                                    ))
                                // A stale success is revalidated; age matters, not just existence.
                                val alreadyTested = modelId == null &&
                                    snapshot.modelCheck(credential.provider, model)
                                        ?.hasFreshOkCheck(System.currentTimeMillis()) == true
                                (modelId == null || model.id == modelId) &&
                                    canProbeModel(credential.provider, model) &&
                                    allowedByPolicy &&
                                    (!confirmedFreeOnly || !alreadyTested)
                            }.map { FreeRoute(credential.provider, it, credentialId = credential.credentialId) }
                        }
                    }.take(if (confirmedFreeOnly && modelId == null) MAX_BATCH_MODELS else Int.MAX_VALUE)
                    // Expansion across credentials is only enqueueing: execution is
                    // bounded by the scheduler's per-call budget (4/provider/day,
                    // 12/day) and credential/route cooldown, manual priority included,
                    // so extra routes are counted and skipped, never probed for free.
                    routes.map { route ->
                        ProbeTask(
                            providerId = route.provider.id,
                            credentialId = route.credentialId,
                            modelId = route.model.id,
                            expectedFingerprint = modelCheckFingerprint(route.provider, route.model),
                            priority = if (isSingleManual) ProbePriority.MANUAL_EXPLICIT else ProbePriority.ONBOARDING,
                            force = isSingleManual,
                            allowNonFreeManual = !confirmedFreeOnly && isSingleManual,
                        )
                    }
                }
                if (tasks.isEmpty()) return@launch
                mutableProgress.value = ModelCheckProgress(
                    running = true,
                    total = tasks.size,
                    activeModelIds = tasks.map { it.modelId }.toSet(),
                )
                val taskKeys = tasks.mapTo(HashSet()) { Triple(it.providerId, it.credentialId, it.modelId) }
                // A batch deferred by inference/quiet/pause outlives any single
                // drainOnce: track completion through the scheduler listener (whoever
                // drains counts), schedule the drain that will run the deferred
                // tasks, and only close progress when every task actually finished.
                // Deferred is not completed and not skipped.
                val pendingKeys = Collections.synchronizedSet(taskKeys.toMutableSet())
                val completion = CompletableDeferred<Unit>()
                val itemListener: ProbeItemFinishedListener = { task, check, skipReason ->
                    val key = Triple(task.providerId, task.credentialId, task.modelId)
                    val deferred = skipReason == ProbeSkipReason.PAUSED ||
                        skipReason == ProbeSkipReason.INFERENCE_ACTIVE_OR_QUIET
                    val finished = !deferred && synchronized(pendingKeys) {
                        val removed = pendingKeys.remove(key)
                        if (removed && pendingKeys.isEmpty()) completion.complete(Unit)
                        removed
                    }
                    if (finished) {
                        mutableProgress.update {
                            it.copy(
                                completed = it.completed + 1,
                                passed = it.passed + if (check?.status == ModelCheckStatus.OK &&
                                    check.toolAuthOrQuotaFailure() == null
                                ) 1 else 0,
                                skipped = it.skipped + if (skipReason != null || check?.status in setOf(ModelCheckStatus.BLOCKED_AUTH, ModelCheckStatus.BLOCKED_QUOTA)) 1 else 0,
                                activeModelIds = it.activeModelIds - task.modelId,
                            )
                        }
                    }
                }
                listener = itemListener
                probeScheduler.addItemFinishedListener(itemListener)
                probeScheduler.enqueueAll(tasks)
                while (synchronized(pendingKeys) { pendingKeys.isNotEmpty() }) {
                    // No-op while a background drain is alive; revives it if
                    // it ended. An explicit manual check drains even while
                    // probes are paused; batch pause is resumed through
                    // resumeReevaluation, which schedules its own drain.
                    if (shouldScheduleModelCheckDrain(
                            isSingleManual = isSingleManual,
                            schedulerPaused = probeScheduler.paused.value,
                            probesPaused = store.settingsFlow.value.freeRouter.probesPaused,
                        )
                    ) {
                        probeScheduler.scheduleDrain()
                    }
                    withTimeoutOrNull(COMPLETION_POLL_MS) { completion.await() }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableProgress.update { it.copy(failedToSave = true) }
            } finally {
                listener?.let { probeScheduler.removeItemFinishedListener(it) }
                mutableProgress.update { it.copy(running = false, activeModelIds = emptySet()) }
            }
        }
    }

    @Synchronized
    fun cancel() { job?.cancel() }

    private companion object {
        const val MAX_BATCH_MODELS = 24
        const val COMPLETION_POLL_MS = 5_000L
    }
}
