package br.com.projetoia.app.data.ai

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.SettingsStore
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

/**
 * Resíduos parciais do relatório ABC (achados 6, 7, 8, 10):
 * janela estreita do watchdog, normalização na thread chamadora e retenção
 * de memo, backoff de credencial no 429 de probe e ephemeral cacheado uma
 * camada acima.
 */
class ResiduosAbcTest {

    @get:Rule
    val temp = TemporaryFolder()

    // --- Achado 6: decisão do watchdog atômica contra progresso/commit ---

    @Test
    fun watchdogProgressRecordedBeforeCheckPreventsTimeout() {
        val state = StreamWatchdogState(startedNanos = 0L)
        // Progress at 29s of a 30s budget: a check at 30.5s must see the
        // fresh progress, not the stale silence snapshot from before it.
        state.progress(nowNanos = 29_000_000_000L)
        assertFalse(
            state.checkTimeout(
                nowNanos = 30_500_000_000L,
                budgetMs = 30_000L,
                postCommitInactivityMs = 120_000L,
                preCommitCapMs = 60_000L,
            ),
        )
    }

    @Test
    fun watchdogCommitBeforeCheckUsesPostCommitCeilingNotBudget() {
        val state = StreamWatchdogState(startedNanos = 0L)
        state.progress(nowNanos = 1_000_000_000L)
        state.commit()
        // Silence of 40s exceeds the 30s pre-commit budget but not the
        // 120s post-commit ceiling: the committed stream must survive.
        assertFalse(
            state.checkTimeout(
                nowNanos = 41_000_000_000L,
                budgetMs = 30_000L,
                postCommitInactivityMs = 120_000L,
                preCommitCapMs = 60_000L,
            ),
        )
        assertTrue(state.isCommitted())
    }

    @Test
    fun watchdogTimeoutClaimIsStickyAgainstLateProgress() {
        val state = StreamWatchdogState(startedNanos = 0L)
        assertTrue(
            state.checkTimeout(
                nowNanos = 31_000_000_000L,
                budgetMs = 30_000L,
                postCommitInactivityMs = 120_000L,
                preCommitCapMs = 60_000L,
            ),
        )
        // A chunk racing in after the claim cannot resurrect the attempt.
        state.progress(nowNanos = 31_100_000_000L)
        assertTrue(state.isTimedOut())
        assertTrue(
            state.checkTimeout(
                nowNanos = 31_200_000_000L,
                budgetMs = 30_000L,
                postCommitInactivityMs = 120_000L,
                preCommitCapMs = 60_000L,
            ),
        )
    }

    @Test
    fun watchdogPreCommitCapAppliesDespiteProgress() {
        val state = StreamWatchdogState(startedNanos = 0L)
        state.progress(nowNanos = 59_000_000_000L)
        assertTrue(
            state.checkTimeout(
                nowNanos = 61_000_000_000L,
                budgetMs = 30_000L,
                postCommitInactivityMs = 120_000L,
                preCommitCapMs = 60_000L,
            ),
        )
    }

    // --- Achado 8: 429 de probe pausa só a rota; evidência de chave pausa a credencial ---

    @Test
    fun probe429PausesOnlyTheRouteNotTheCredential() {
        val limiter = InferenceActivityLimiter(now = { 1_000_000L })
        val providerId = Uuid.random()
        val limitedModel = Uuid.random()
        val siblingModel = Uuid.random()
        limiter.recordFailureSignal(
            providerId = providerId,
            credentialId = "cred-1",
            modelId = limitedModel,
            classification = classifyRoutingFailure(httpStatus = 429, retryAfterMs = 120_000L),
            nowMs = 1_000_000L,
        )
        assertTrue(limiter.isInBackoff(providerId, "cred-1", limitedModel, nowMs = 1_001_000L))
        assertFalse(
            "429 must not pause sibling models on the same credential",
            limiter.isInBackoff(providerId, "cred-1", siblingModel, nowMs = 1_001_000L),
        )
    }

    @Test
    fun authFailureStillPausesTheWholeCredential() {
        val limiter = InferenceActivityLimiter(now = { 1_000_000L })
        val providerId = Uuid.random()
        limiter.recordFailureSignal(
            providerId = providerId,
            credentialId = "cred-1",
            modelId = Uuid.random(),
            classification = classifyRoutingFailure(httpStatus = 401),
            nowMs = 1_000_000L,
        )
        assertTrue(
            "401 is key evidence: sibling models stay paused",
            limiter.isInBackoff(providerId, "cred-1", Uuid.random(), nowMs = 1_001_000L),
        )
    }

    // --- Achado 10: ephemeral não é cacheado em nenhuma camada ---

    @Test
    fun ephemeralValueIsNotCachedByIdentityMemo() {
        val owner = Any()
        var computes = 0
        val first = identityMemo(owner, "k") { computes++; "ephemeral:abc" }
        val second = identityMemo(owner, "k") { computes++; "ephemeral:abc" }
        assertEquals("ephemeral:abc", first)
        assertEquals("ephemeral:abc", second)
        assertEquals("ephemeral fallback must be recomputed, never memoised", 2, computes)
        // A stable value still memoises.
        identityMemo(owner, "stable") { computes++; "stable-value" }
        identityMemo(owner, "stable") { computes++; "other" }
        assertEquals(3, computes)
    }

    @Test
    fun ephemeralCredentialIdsAreNotCachedPerProviderInstance() {
        val provider = ProviderSetting.OpenAI(
            name = "P",
            baseUrl = "https://p.example.com/v1",
            apiKey = "sk-residuo-${System.nanoTime()}",
            models = listOf(Model(modelId = "m1", chatSupported = true)),
        )
        val first = provider.resolvedCredentials()
        if (first.single().credentialId.startsWith("ephemeral:")) {
            assertNotSame(
                "ephemeral credential ids must not be served from the per-instance cache",
                first,
                provider.resolvedCredentials(),
            )
        }
    }

    // --- Achado 7 (retenção): memo por dono com teto ---

    @Test
    fun identityMemoEntriesPerOwnerAreBounded() {
        val owner = Any()
        var computes = 0
        repeat(600) { i -> identityMemo(owner, "k$i") { computes++; "v$i" } }
        val before = computes
        assertEquals("v599", identityMemo(owner, "k599") { computes++; "new" })
        assertEquals("recent entries survive", before, computes)
        identityMemo(owner, "k0") { computes++; "recomputed" }
        assertEquals("oldest entry of the same owner is evicted at the cap", before + 1, computes)
    }

    // --- Achado 7 (thread): normalização pesada fora da thread chamadora ---

    private fun openStore(): Pair<SettingsStore, CoroutineScope> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val disk = PreferenceDataStoreFactory.create(scope = scope) {
            File(temp.root, "settings-${System.nanoTime()}.preferences_pb")
        }
        return SettingsStore(disk, scope) to scope
    }

    private fun bigProviders() = (1..2).map { p ->
        ProviderSetting.OpenAI(
            name = "Provider$p",
            baseUrl = "https://api$p.example.com/v1",
            apiKey = "sk-$p",
            models = (1..400).map { m ->
                Model(modelId = "model-$m", displayName = "model-$m", chatSupported = true)
            },
        )
    }

    @Test
    fun largeSettingsUpdateAppliesOffCallerThreadAndInOrder() = runBlocking {
        val (store, scope) = openStore()
        try {
            store.awaitLoaded()
            store.update { it.copy(providers = bigProviders(), webServerPort = 0) }
            val callerThread = Thread.currentThread().name.substringBefore(" @")
            val applyThreads = java.util.Collections.synchronizedSet(mutableSetOf<String>())
            // Concurrent increments on a large catalog: every update must
            // apply exactly once, on top of the latest state, off the
            // caller thread (normalisation + deep equals are the cost).
            coroutineScope {
                (1..8).map {
                    launch(Dispatchers.Default) {
                        repeat(25) {
                            store.update { settings ->
                                applyThreads += Thread.currentThread().name.substringBefore(" @")
                                settings.copy(webServerPort = settings.webServerPort + 1)
                            }
                        }
                    }
                }.joinAll()
            }
            assertEquals(200, store.settingsFlow.value.webServerPort)
            assertTrue("apply must run off the caller thread", applyThreads.none { it == callerThread })
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
        }
    }

    @Test
    fun smallSettingsUpdateStillPublishesSynchronously() = runBlocking {
        val (store, scope) = openStore()
        try {
            store.awaitLoaded()
            // Typing/slider contract: a cheap update is visible in
            // settingsFlow before the launched coroutine suspends.
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                store.update { it.copy(titlePrompt = "sync") }
            }
            assertEquals("sync", store.settingsFlow.value.titlePrompt)
            job.join()
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
        }
    }

    @Test
    fun sequentialLargeUpdatesKeepCallerOrder() = runBlocking {
        val (store, scope) = openStore()
        try {
            store.awaitLoaded()
            store.update { it.copy(providers = bigProviders(), titlePrompt = "") }
            val applied = AtomicInteger(0)
            val callerThread = Thread.currentThread().name.substringBefore(" @")
            val applyThreads = java.util.Collections.synchronizedSet(mutableSetOf<String>())
            // Launched in order from one thread, absolute-value writes must
            // land in that order — never an older value overwriting a newer.
            val jobs = (1..30).map { i ->
                launch(start = CoroutineStart.UNDISPATCHED) {
                    store.update {
                        applyThreads += Thread.currentThread().name.substringBefore(" @")
                        it.copy(titlePrompt = "v$i")
                    }
                    applied.incrementAndGet()
                }
            }
            jobs.joinAll()
            assertEquals(30, applied.get())
            assertEquals("v30", store.settingsFlow.value.titlePrompt)
            assertNotEquals("", store.settingsFlow.value.titlePrompt)
            assertTrue(
                "large-catalog apply must leave caller thread $callerThread, ran on $applyThreads",
                applyThreads.none { it == callerThread },
            )
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelAndJoin()
        }
    }
}
