package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import kotlin.uuid.Uuid

internal const val CATALOG_INTERVAL_MS = 12 * 60 * 60_000L
internal const val CHECK_VALIDITY_MS = 7 * 24 * 60 * 60_000L

internal fun Settings.mergeProviderCatalog(provider: ProviderSetting, catalog: List<Model>, now: Long): Settings {
    val current = providers.firstOrNull { it.id == provider.id } ?: return this
    if (providerConnectionFingerprint(current) != providerConnectionFingerprint(provider)) return this
    // Empty successful catalogs are recorded, not mistaken for inference access.
    val byName = catalog.distinctBy { it.modelId }.associateBy { it.modelId }
    val oldIds = current.models.mapTo(HashSet()) { it.modelId }
    val discovered = conversationalCatalog(catalog)
    val updatedModels = current.models.map { old ->
        val fresh = byName[old.modelId]
        // Preserve verified capabilities and UUIDs. Explicit provider deactivation still wins.
        if (fresh == null) old else old.copy(
            chatSupported = if (fresh.chatSupported == false) false else old.chatSupported ?: fresh.chatSupported,
            abilities = (old.abilities + fresh.abilities).distinct(),
            // Limits are evidence from this catalog fetch, replaced wholesale
            // like pricing: if the fresh catalog omits the context, the old
            // value is unconfirmed and must not be announced (Programming
            // requires context confirmed in the current merge).
            contextLength = fresh.contextLength,
            maxOutputTokens = fresh.maxOutputTokens,
            // Pricing evidence is replaced wholesale: if the catalog stops
            // reporting zero price, the old confirmation must not survive.
            pricing = fresh.pricing,
        )
    } + discovered.filter { it.modelId !in oldIds }
    val missing = current.models.filter { it.modelId !in byName && it.modelId != "openrouter/free" }.map { it.modelId }
    val state = ProviderCatalogState(current.id, providerCatalogFingerprint(current), now, now, ModelCheckStatus.OK,
        missingModelIds = missing, modelCount = discovered.size)
    return copy(providers = providers.map { if (it.id == current.id) current.copyProvider(models = updatedModels) else it },
        freeRouter = freeRouter.copy(catalogs = freeRouter.catalogs.filterNot { it.providerId == current.id } + state))
}

internal fun Settings.recordCatalogFailure(provider: ProviderSetting, error: Throwable, now: Long): Settings {
    val current = providers.firstOrNull { it.id == provider.id } ?: return this
    if (providerConnectionFingerprint(current) != providerConnectionFingerprint(provider)) return this
    val previous = catalogState(current)
    val state = ProviderCatalogState(current.id, providerCatalogFingerprint(current), now,
        checkedAt = previous?.checkedAt ?: 0, status = modelCheckFailure(error), httpStatus = routingFailureCode(error),
        missingModelIds = previous?.missingModelIds.orEmpty(), modelCount = previous?.modelCount ?: 0)
    return copy(freeRouter = freeRouter.copy(catalogs = freeRouter.catalogs.filterNot { it.providerId == current.id } + state))
}

internal fun Settings.providerProbeCandidates(
    provider: ProviderSetting,
    force: Boolean,
    now: Long,
    requireAutomaticManagement: Boolean = true,
    limit: Int = 4,
): List<Model> {
    if (requireAutomaticManagement && !freeRouter.automaticManagement) return emptyList()
    return provider.models.filter { model ->
        model.id !in freeRouter.excludedModelIds && canProbeModel(provider, model) && catalogAllows(provider, model) &&
            (isConfirmedFreeProbe(provider, model) || hasProbeConsent(provider, model)) &&
            (routeHealth(provider, model)?.cooldownUntil ?: 0) <= now &&
            (force || modelCheck(provider, model)?.let { it.status == ModelCheckStatus.OK && now - it.checkedAt < CHECK_VALIDITY_MS } != true)
    }.sortedWith(compareByDescending<Model> { routeScore(it, "programação código análise") + routeLearningScore(routeHealth(provider, it)) }
        .thenBy { it.modelId })
        .take(limit)
}

internal fun Settings.automaticProbeCandidates(provider: ProviderSetting, force: Boolean, now: Long): List<Model> =
    providerProbeCandidates(provider, force, now, requireAutomaticManagement = true, limit = 4)

internal data class AutomaticSelectionProgress(val running: Boolean = false, val completed: Int = 0, val total: Int = 0, val activeProviders: Set<Uuid> = emptySet(), val tested: Int = 0, val failedToSave: Boolean = false)

/** Provider metadata is checked at most twice daily; inference probes need explicit/free consent. */
internal class ProviderCatalogManager(
    private val store: SettingsStore,
    private val providers: ProviderManager,
    private val scope: CoroutineScope,
) {
    private val mutableProgress = MutableStateFlow(AutomaticSelectionProgress())
    val progress = mutableProgress.asStateFlow()
    private var job: Job? = null
    private var pendingForce = false
    private var pendingProviderId: Uuid? = null

    @Synchronized fun start(force: Boolean = false, providerId: Uuid? = null) {
        if (job?.isCompleted == false) {
            if (force) {
                pendingProviderId = if (!pendingForce || pendingProviderId == providerId) providerId else null
                pendingForce = true
            }
            return
        }
        mutableProgress.value = AutomaticSelectionProgress(running = true)
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val settings = store.awaitLoaded()
                val now = System.currentTimeMillis()
                val configured = settings.providers.filter { provider ->
                    (providerId == null || provider.id == providerId) && provider.enabled &&
                        provider is ProviderSetting.ApiKey &&
                        (provider.apiKey.isNotBlank() || isPollinationsAnonymousProvider(provider))
                }.filter { provider ->
                    val previous = settings.catalogState(provider)
                    val interval = if (previous?.status == ModelCheckStatus.OK) CATALOG_INTERVAL_MS else 15 * 60_000L
                    force || previous == null || now - previous.attemptedAt >= interval
                }
                mutableProgress.update { it.copy(total = configured.size) }
                val semaphore = Semaphore(2)
                coroutineScope {
                    configured.forEach { provider -> launch {
                        semaphore.withPermit {
                            mutableProgress.update { it.copy(activeProviders = it.activeProviders + provider.id) }
                            try { kotlinx.coroutines.withTimeoutOrNull(90_000) { refresh(provider, force, explicitProvider = providerId != null) } }
                            finally { mutableProgress.update { it.copy(completed = it.completed + 1, activeProviders = it.activeProviders - provider.id) } }
                        }
                    } }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { mutableProgress.update { it.copy(failedToSave = true) } }
            finally {
                synchronized(this@ProviderCatalogManager) {
                    mutableProgress.update { it.copy(running = false, activeProviders = emptySet()) }
                    job = null
                    if (pendingForce) {
                        val nextProvider = pendingProviderId
                        pendingForce = false
                        pendingProviderId = null
                        start(force = true, providerId = nextProvider)
                    }
                }
            }
        }
        job?.start()
    }

    @Synchronized fun cancel() { pendingForce = false; pendingProviderId = null; job?.cancel() }

    private suspend fun refresh(original: ProviderSetting, force: Boolean, explicitProvider: Boolean = false) {
        val listed: List<Model>
        try {
            listed = withTimeout(20_000) { providers.getProviderByType(original).listModels(original) }
        } catch (cancelled: kotlinx.coroutines.TimeoutCancellationException) {
            store.update { it.recordCatalogFailure(original, java.net.SocketTimeoutException(), System.currentTimeMillis()) }
            return
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            store.update { it.recordCatalogFailure(original, failure, System.currentTimeMillis()) }
            return
        }
        store.update { it.mergeProviderCatalog(original, listed, System.currentTimeMillis()) }
        val settings = store.awaitLoaded()
        val provider = settings.providers.firstOrNull { it.id == original.id } ?: return
        val canAutoProbe = settings.freeRouter.automaticManagement || explicitProvider
        if (providerConnectionFingerprint(provider) != providerConnectionFingerprint(original) || !canAutoProbe) return
        val now = System.currentTimeMillis()
        val maxCandidates = if (explicitProvider) 8 else 4
        val maxPassed = if (explicitProvider) 4 else 2
        val candidates = settings.providerProbeCandidates(
            provider = provider,
            force = force,
            now = now,
            requireAutomaticManagement = !explicitProvider,
            limit = maxCandidates,
        )
        var passed = 0
        var probed = 0
        // Each credential is probed separately; the probe budget counts
        // credential+model pairs, never an invisible rotation.
        credentialLoop@ for (credential in provider.resolvedCredentials()) {
            for (model in candidates) {
                if (probed >= maxCandidates || passed >= maxPassed) break@credentialLoop
                val latest = store.awaitLoaded()
                val currentProvider = latest.providers.firstOrNull { it.id == provider.id } ?: return
                val currentCredential = currentProvider.resolvedCredentials()
                    .firstOrNull { it.credentialId == credential.credentialId } ?: continue
                val currentModel = currentProvider.models.firstOrNull { it.id == model.id } ?: continue
                if ((!explicitProvider && !latest.freeRouter.automaticManagement) ||
                    modelCheckFingerprint(currentCredential.provider, currentModel) !=
                    modelCheckFingerprint(credential.provider, model)
                ) return
                if (!latest.isConfirmedFreeProbe(currentCredential.provider, currentModel) &&
                    !latest.hasProbeConsent(currentCredential.provider, currentModel)
                ) continue
                probed++
                val check = ModelProbe({ providers.getProviderByType(it) })
                    .check(currentCredential.provider, currentModel)
                store.update { current ->
                    var updated = current.recordModelCheck(check)
                    val p = updated.providers.firstOrNull { it.id == currentProvider.id }
                    val m = p?.models?.firstOrNull { it.id == currentModel.id }
                    if (p != null && m != null &&
                        updated.modelCheck(currentCredential.provider, m)?.checkedAt == check.checkedAt
                    ) {
                        probeObservationOrNull(check)?.let { observation ->
                            updated = updated.recordRouteObservation(
                                FreeRoute(currentCredential.provider, m, credentialId = credential.credentialId),
                                observation,
                                now = check.checkedAt,
                            )
                        }
                    }
                    if (p != null && m != null && m.id !in updated.freeRouter.excludedModelIds &&
                        (updated.freeRouter.automaticManagement || explicitProvider) &&
                        updated.modelCheck(currentCredential.provider, m)?.status == ModelCheckStatus.OK &&
                        (updated.isConfirmedFreeProbe(currentCredential.provider, m) ||
                            updated.hasChatConsent(currentCredential.provider, m))
                    ) {
                        updated = updated.copy(freeRouter = updated.freeRouter.copy(
                            enabled = updated.freeRouter.enabled || updated.freeRouter.automaticManagement,
                            approvedModelIds = (updated.freeRouter.approvedModelIds + m.id).distinct(),
                        ))
                    }
                    updated
                }
                mutableProgress.update { it.copy(tested = it.tested + 1) }
                if (check.status == ModelCheckStatus.OK) passed++
                if (check.status in setOf(ModelCheckStatus.AUTH_ERROR, ModelCheckStatus.QUOTA)) break
            }
        }
        // Previously checked models are reused without sending another prompt.
        store.update { current ->
            val p = current.providers.firstOrNull { it.id == provider.id } ?: return@update current
            if (!current.freeRouter.automaticManagement && !explicitProvider) return@update current
            val ready = p.models.filter { model ->
                model.id !in current.freeRouter.excludedModelIds && current.catalogAllows(p, model) &&
                    p.resolvedCredentials().any { credential ->
                        current.hasPassedModelCheck(credential.provider, model) &&
                            (current.isConfirmedFreeProbe(credential.provider, model) ||
                                current.hasChatConsent(credential.provider, model))
                    }
            }.map { it.id }
            current.copy(freeRouter = current.freeRouter.copy(enabled = current.freeRouter.enabled || (current.freeRouter.automaticManagement && ready.isNotEmpty()),
                approvedModelIds = (current.freeRouter.approvedModelIds + ready).distinct()))
        }
    }
}
