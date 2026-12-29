package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
    // Keyless lanes keep only allowlisted starters: the catalog must not
    // dump paid-looking models into the manual selector, and non-starters
    // already stored are pruned on merge.
    val keyless = isKeylessAnonymousProvider(current)
    val discovered = conversationalCatalog(catalog)
        .filter { !keyless || isKeylessStarterModel(current, it) }
    val updatedModels = current.models
        .filter { !keyless || isKeylessStarterModel(current, it) }
        .map { old ->
        val fresh = byName[old.modelId]
        // Preserve verified capabilities and UUIDs. Explicit provider deactivation still wins.
        if (fresh == null) old else run {
            val (contextLength, contextIsPrior) = mergedContextLength(fresh, old)
            old.copy(
            chatSupported = if (fresh.chatSupported == false) false else old.chatSupported ?: fresh.chatSupported,
            abilities = (old.abilities + fresh.abilities).distinct(),
            // Catalog context is proof and replaces wholesale; omission
            // falls back to the marked models.dev prior (surviving merges),
            // which Programming's 32k gate rejects as not catalog-known.
            contextLength = contextLength,
            contextLengthIsPrior = contextIsPrior,
            maxOutputTokens = fresh.maxOutputTokens,
            // Pricing evidence is replaced wholesale: if the catalog stops
            // reporting zero price, the old confirmation must not survive.
            pricing = fresh.pricing,
            )
        }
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

/**
 * Background health-probe candidates (modelos v2): confirmed-free routes
 * and chat-trusted providers only, never a paid/unreadable price, never an
 * excluded model, never during cooldown. No per-model authorization and
 * no mandatory screen: the scheduler budget (4/provider/day, 12/day) and
 * the quiet window bound execution, and a failed probe leaves the pool
 * through the existing cooldown until a later probe heals it.
 */
internal fun Settings.providerProbeCandidates(
    provider: ProviderSetting,
    force: Boolean,
    now: Long,
    requireAutomaticManagement: Boolean = true,
    limit: Int = 4,
): List<Model> {
    if (requireAutomaticManagement && !freeRouter.automaticManagement) return emptyList()
    if (!keylessStartersAllowed(provider)) return emptyList()
    return provider.models.filter { model ->
        model.id !in freeRouter.excludedModelIds && canProbeModel(provider, model) &&
            isAutomaticRouteCandidate(provider, model) && catalogAllows(provider, model) &&
            (isConfirmedFreeProbe(provider, model) ||
                provider.resolvedCredentials().any {
                    isChatTrustSufficientForModel(provider, it.credentialId, model)
                }) &&
            (routeHealth(provider, model)?.cooldownUntil ?: 0) <= now &&
            (force || modelCheck(provider, model)?.hasFreshOkCheck(now) != true)
    }.sortedWith(compareByDescending<Model> { routeScore(it, "programação código análise") + routeLearningScore(routeHealth(provider, it)) }
        .thenBy { it.modelId })
        .take(limit)
}

internal fun Settings.automaticProbeCandidates(provider: ProviderSetting, force: Boolean, now: Long): List<Model> =
    providerProbeCandidates(provider, force, now, requireAutomaticManagement = true, limit = 4)

internal data class AutomaticSelectionProgress(val running: Boolean = false, val completed: Int = 0, val total: Int = 0, val activeProviders: Set<Uuid> = emptySet(), val tested: Int = 0, val failedToSave: Boolean = false)

/** Provider metadata is checked at most twice daily; inference probes go through the single budgeted ProbeScheduler. */
internal class ProviderCatalogManager(
    private val store: SettingsStore,
    private val providers: ProviderManager,
    private val scope: CoroutineScope,
    private val probeScheduler: ProbeScheduler = ProbeScheduler(
        store = store,
        providerManager = providers,
        limiter = InferenceActivityLimiter(),
        scope = scope,
    ),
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
        // AppScope is Main: catalog merge + settings normalization over
        // thousands of models must not run there (ANR on real upgrades).
        job = scope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
            try {
                val settings = store.awaitLoaded()
                val now = System.currentTimeMillis()
                val configured = settings.providers.filter { provider ->
                    (providerId == null || provider.id == providerId) && provider.enabled &&
                        provider is ProviderSetting.ApiKey &&
                        (provider.apiKey.isNotBlank() ||
                            (settings.keylessStartersAllowed(provider) &&
                                isKeylessAnonymousProvider(provider)))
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

    suspend fun pauseReevaluation() {
        cancel()
        probeScheduler.pauseReevaluation()
    }

    suspend fun resumeReevaluation() {
        probeScheduler.resumeReevaluation()
        probeScheduler.scheduleDrain()
    }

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
        // Boot/background probes wait for the migration notice: the user
        // sees (and can revoke/confirm trust) before any probe spends.
        // An explicit provider save (onboarding) is the user's own action.
        if (!settings.freeRouter.probesPaused &&
            (explicitProvider || !settings.freeRouter.providerTrustNoticePending)
        ) {
            val priority = if (explicitProvider) ProbePriority.ONBOARDING else ProbePriority.STEADY_STATE
            probeScheduler.enqueueProviderCandidates(
                providerId = provider.id,
                priority = priority,
                force = force,
            )
            probeScheduler.drainOnce { _, check, _ ->
                if (check != null) {
                    mutableProgress.update { it.copy(tested = it.tested + 1) }
                }
            }
        }
        // Modelos v2: catalog merge alone puts confirmed-free (and, under
        // provider trust, unknown-cost) models in the automatic pool.
        // There is no approval list to maintain and no check to pass first;
        // probes above only feed health/cooldown in the background.
    }
}
