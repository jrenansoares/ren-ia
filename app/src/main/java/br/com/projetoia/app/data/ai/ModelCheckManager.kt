package br.com.projetoia.app.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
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

/** One active batch, at most three provider connections and one request per connection at a time. */
internal class ModelCheckManager(
    private val store: SettingsStore,
    private val scope: CoroutineScope,
    private val probe: ModelProbe,
    private val pauseMs: Long = 1_200,
) {
    constructor(store: SettingsStore, manager: ProviderManager, scope: CoroutineScope) :
        this(store, scope, ModelProbe({ manager.getProviderByType(it) }))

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
        val snapshot = store.settingsFlow.value
        val routes = snapshot.providers.filter { providerId == null || it.id == providerId }.flatMap { provider ->
            provider.resolvedCredentials().flatMap { credential ->
                provider.models.filter { model ->
                    val allowedByPolicy = !confirmedFreeOnly ||
                        snapshot.isConfirmedFreeProbe(credential.provider, model) ||
                        (includeAuthorized && snapshot.hasProbeConsent(credential.provider, model))
                    // A stale success is revalidated; age matters, not just existence.
                    val alreadyTested = modelId == null &&
                        snapshot.modelCheck(credential.provider, model)?.let {
                            it.status == ModelCheckStatus.OK &&
                                System.currentTimeMillis() - it.checkedAt < CHECK_VALIDITY_MS
                        } == true
                    (modelId == null || model.id == modelId) &&
                        canProbeModel(credential.provider, model) &&
                        allowedByPolicy &&
                        (!confirmedFreeOnly || !alreadyTested)
                }.map { FreeRoute(credential.provider, it, credentialId = credential.credentialId) }
            }
        }.take(if (confirmedFreeOnly && modelId == null) MAX_BATCH_MODELS else Int.MAX_VALUE)
        if (routes.isEmpty()) return
        mutableProgress.value = ModelCheckProgress(running = true, total = routes.size)
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val semaphore = Semaphore(3)
                coroutineScope {
                    routes.groupBy { it.provider.id }.values.forEach { group ->
                        launch {
                            semaphore.withPermit {
                                var blockStatus: ModelCheckStatus? = null
                                group.forEachIndexed { index, route ->
                                    currentCoroutineContext().ensureActive()
                                    val latest = store.settingsFlow.value
                                    val currentProvider = latest.providers.firstOrNull { it.id == route.provider.id }
                                        ?.resolvedCredentials()
                                        ?.firstOrNull { it.credentialId == route.credentialId }?.provider
                                    val currentModel = latest.providers.firstOrNull { it.id == route.provider.id }
                                        ?.models?.firstOrNull { it.id == route.model.id }
                                    // Recheck consent/zero-price for this exact
                                    // credential at execution time; a revocation
                                    // after the batch was queued stops the probe.
                                    val stillAllowed = !confirmedFreeOnly ||
                                        latest.isConfirmedFreeProbe(currentProvider ?: route.provider, currentModel ?: route.model) ||
                                        (includeAuthorized && latest.hasProbeConsent(currentProvider ?: route.provider, currentModel ?: route.model))
                                    if (currentProvider == null || currentModel == null || !stillAllowed ||
                                        modelCheckFingerprint(currentProvider, currentModel) != modelCheckFingerprint(route.provider, route.model)) {
                                        mutableProgress.update { it.copy(completed = it.completed + 1, skipped = it.skipped + 1) }
                                        return@forEachIndexed
                                    }
                                    if (index > 0 && blockStatus == null) delay(pauseMs)
                                    mutableProgress.update { it.copy(activeModelIds = it.activeModelIds + currentModel.id) }
                                    val check = if (blockStatus != null) ModelCheck(
                                        currentProvider.id,
                                        currentModel.id,
                                        modelCheckFingerprint(currentProvider, currentModel),
                                        System.currentTimeMillis(),
                                        0,
                                        if (blockStatus == ModelCheckStatus.AUTH_ERROR) ModelCheckStatus.BLOCKED_AUTH else ModelCheckStatus.BLOCKED_QUOTA,
                                        credentialId = route.credentialId,
                                    ) else probe.check(currentProvider, currentModel)
                                    currentCoroutineContext().ensureActive()
                                    store.update { latestSettings ->
                                        var updated = latestSettings.recordModelCheck(check)
                                        val p = updated.providers.firstOrNull { it.id == currentProvider.id }
                                        val m = p?.models?.firstOrNull { it.id == currentModel.id }
                                        if (p != null && m != null &&
                                            updated.modelCheck(currentProvider, m)?.checkedAt == check.checkedAt
                                        ) {
                                            probeObservationOrNull(check)?.let { observation ->
                                                updated = updated.recordRouteObservation(
                                                    FreeRoute(currentProvider, m, credentialId = route.credentialId),
                                                    observation,
                                                    now = check.checkedAt,
                                                )
                                            }
                                        }
                                        updated
                                    }
                                    if (check.status in setOf(ModelCheckStatus.AUTH_ERROR, ModelCheckStatus.QUOTA)) blockStatus = check.status
                                    mutableProgress.update { it.copy(
                                        completed = it.completed + 1,
                                        passed = it.passed + if (check.status == ModelCheckStatus.OK) 1 else 0,
                                        skipped = it.skipped + if (check.status in setOf(ModelCheckStatus.BLOCKED_AUTH, ModelCheckStatus.BLOCKED_QUOTA)) 1 else 0,
                                        activeModelIds = it.activeModelIds - currentModel.id,
                                    ) }
                                }
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableProgress.update { it.copy(failedToSave = true) }
            } finally {
                mutableProgress.update { it.copy(running = false, activeModelIds = emptySet()) }
            }
        }
        job?.start()
    }

    @Synchronized
    fun cancel() { job?.cancel() }

    private companion object {
        const val MAX_BATCH_MODELS = 24
    }
}
