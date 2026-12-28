package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Fatia 1 da auditoria 27/12/2026: verdade e segurança. */
class Fatia1AuditoriaTest {

    @Test
    fun automaticIsFactoryDefault() {
        val defaults = FreeRouterSettings()
        assertTrue(defaults.enabled)
        assertTrue(defaults.automaticManagement)
        assertEquals(ModelSelectionMode.AUTO, defaults.selectionMode)
        assertTrue(defaults.keylessStartersEnabled)
    }

    private fun kilo(models: List<Model>) = ProviderSetting.OpenAI(
        name = "Kilo (Sem chave)",
        baseUrl = "https://api.kilo.ai/api/gateway/v1",
        apiKey = "",
        models = models,
    )

    private fun chatModel(modelId: String) = Model(
        modelId = modelId,
        displayName = modelId,
        chatSupported = true,
        contextLength = 128_000,
    )

    @Test
    fun keylessSwitchOffKeepsStartersOutOfPool() {
        val starter = chatModel("kilo-auto/free")
        val provider = kilo(listOf(starter))
        val on = Settings(providers = listOf(provider))
        assertTrue(
            on.evaluateAutomaticRoutes(RouteHardFilterSpec())
                .eligible.any { it.model.id == starter.id },
        )
        val off = on.copy(
            freeRouter = on.freeRouter.copy(keylessStartersEnabled = false),
        )
        val report = off.evaluateAutomaticRoutes(RouteHardFilterSpec())
        assertFalse(report.eligible.any { it.model.id == starter.id })
        assertEquals(
            RouteBlockReason.EXCLUDED_BY_USER,
            report.blocked.firstOrNull { it.model.id == starter.id }?.reason,
        )
    }

    // Review hole: the switch must also close the starter/manual fallback
    // lanes inside Automatic (ChatRequestFactory) and queued probes
    // (ProbeScheduler revalidation), not only the ranked pool. Both lanes
    // gate on this helper; an explicit pin never goes through it.
    @Test
    fun keylessSwitchOffBlocksStarterAndManualFallbackLanes() {
        val starter = chatModel("openai-fast")
        val pollinations = ProviderSetting.OpenAI(
            name = "Ren Inicial",
            baseUrl = "https://text.pollinations.ai/openai/v1",
            apiKey = "",
            models = listOf(starter),
        )
        val on = Settings(providers = listOf(pollinations))
        assertTrue(on.keylessStartersAllowed(pollinations))
        val off = on.copy(
            freeRouter = on.freeRouter.copy(keylessStartersEnabled = false),
        )
        assertFalse(off.keylessStartersAllowed(pollinations))
        // A real key on the same host is an authenticated account, not an
        // anonymous starter: the switch does not block it.
        val keyed = pollinations.copy(apiKey = "real-key")
        assertTrue(off.keylessStartersAllowed(keyed))
        assertTrue(off.keylessStartersAllowed(null))
    }

    @Test
    fun queuedKeylessProbeDoesNotRunAfterSwitchOff() = runBlocking {
        val starter = chatModel("kilo-auto/free")
        val provider = kilo(listOf(starter))
        val on = Settings(providers = listOf(provider))
        var current = on
        val repo = object : ProbeSettingsRepository {
            override suspend fun read(): Settings = current
            override suspend fun update(transform: (Settings) -> Settings) {
                current = transform(current)
            }
        }
        val calls = AtomicInteger(0)
        val fake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ) = error("probe must not contact the provider")

            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ) = flow {
                calls.incrementAndGet()
                emit(StreamChunk.TextDelta("t", "OK"))
            }
        }
        val nowMs = 1_000_000L
        val scheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ fake }, now = { nowMs }),
            limiter = InferenceActivityLimiter(now = { nowMs }),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            now = { nowMs },
        )
        val cred = provider.resolvedCredentials().single()
        scheduler.enqueue(
            ProbeTask(
                providerId = provider.id,
                credentialId = cred.credentialId,
                modelId = starter.id,
                expectedFingerprint = modelCheckFingerprint(cred.provider, starter),
                priority = ProbePriority.STEADY_STATE,
                includeToolProbe = false,
            ),
        )
        // User turns starters off while the probe sits in the queue.
        current = on.copy(
            freeRouter = on.freeRouter.copy(keylessStartersEnabled = false),
        )
        val report = scheduler.drainOnce()
        assertEquals(0, calls.get())
        assertEquals(0, report.executed)
        assertEquals(
            1,
            report.skippedByReason[ProbeSkipReason.CONSENT_OR_PRICE_BLOCKED],
        )
    }

    @Test
    fun catalogMergePrunesNonStarterKeylessModels() {
        val starter = chatModel("kilo-auto/free")
        val paidLooking = chatModel("anthropic/claude-opus-5.6")
        val provider = kilo(listOf(starter, paidLooking))
        val settings = Settings(providers = listOf(provider))
        val merged = settings.mergeProviderCatalog(
            provider,
            listOf(
                chatModel("kilo-auto/free"),
                chatModel("anthropic/claude-opus-5.6"),
                chatModel("openai/gpt-6.3-astra"),
                chatModel("vendor/model:free"),
            ),
            now = 1_000L,
        )
        val ids = merged.providers.single().models.map { it.modelId }
        assertEquals(listOf("kilo-auto/free", "vendor/model:free"), ids)
    }

    @Test
    fun tpsNeedsSustainedWindowAndOutput() {
        assertNull(measuredTps(completionTokens = 25, windowMs = 15L))
        assertNull(measuredTps(completionTokens = 31, windowMs = 2_000L))
        assertNull(measuredTps(completionTokens = 100, windowMs = 999L))
        assertEquals(50.0, measuredTps(completionTokens = 100, windowMs = 2_000L)!!, 0.001)
    }

    private fun route(name: String, modelId: String): FreeRoute {
        val model = Model(
            modelId = modelId,
            displayName = modelId,
            chatSupported = true,
            abilities = listOf(ModelAbility.TOOL),
        )
        val provider = ProviderSetting.OpenAI(
            name = name,
            baseUrl = "https://${name.lowercase()}.test/v1",
            apiKey = "key",
            models = listOf(model),
        )
        return FreeRoute(provider = provider, model = model, credentialId = "cred-$modelId")
    }

    private fun streamProvider(
        block: suspend kotlinx.coroutines.flow.FlowCollector<StreamChunk>.(ProviderSetting, TextGenerationParams) -> Unit,
    ): (ProviderSetting) -> Provider<ProviderSetting> = { setting ->
        object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ) = error("stream only")

            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ) = flow { block(setting, params) }
        }
    }

    // Post-commit silence in the live stream dies on the inactivity ceiling
    // instead of holding until the provider read timeout (10 min).
    @Test
    fun streamPostCommitSilenceDiesOnWatchdog() = runBlocking {
        val hung = route("Hung", "hung-model")
        val router = FreeRoutingProvider(
            resolve = streamProvider { _, _ ->
                emit(StreamChunk.TextDelta("t", "partial "))
                delay(5_000L)
                emit(StreamChunk.TextDelta("t", "too late"))
            },
            candidates = listOf(hung),
            status = MutableStateFlow(null),
            postCommitInactivityMs = 300L,
        )
        val startedAt = System.currentTimeMillis()
        val chunks = mutableListOf<StreamChunk>()
        try {
            router.streamText(
                hung.provider,
                listOf(UIMessage.user("hi")),
                TextGenerationParams(hung.model),
            ).toList(chunks)
            fail("hung stream must fail, not complete")
        } catch (_: Exception) {
            // Expected: inactivity timeout surfaces as an error.
        }
        assertTrue(chunks.any { it is StreamChunk.TextDelta })
        assertTrue(
            "post-commit silence must die near 300ms",
            System.currentTimeMillis() - startedAt < 2_000L,
        )
    }

    // Reasoning deltas renew silence but never the absolute pre-commit cap:
    // an attempt that only reasons past the total deadline fails over.
    @Test
    fun preCommitReasoningCannotOutliveTotalDeadline() = runBlocking {
        val reasoner = route("Reasoner", "reasoner-model")
        val backup = route("Backup", "backup-model")
        val attempted = mutableListOf<String>()
        val router = FreeRoutingProvider(
            resolve = streamProvider { _, params ->
                attempted += params.model.modelId
                if (params.model.modelId == "reasoner-model") {
                    // Reasoning outlives the absolute cap (~4.8s of the 6s
                    // deadline) with >1s left for the backup attempt, so
                    // scheduler jitter cannot starve the failover.
                    repeat(40) {
                        delay(200L)
                        emit(StreamChunk.ReasoningDelta("r", "thinking $it "))
                    }
                    emit(StreamChunk.TextDelta("t", "too late"))
                    emit(StreamChunk.Finish(finishReason = "stop"))
                } else {
                    emit(StreamChunk.TextDelta("t", "backup answer"))
                    emit(StreamChunk.Finish(finishReason = "stop"))
                }
            },
            candidates = listOf(reasoner, backup),
            status = MutableStateFlow(null),
            totalFailoverDeadlineMs = 6_000L,
        )
        val startedAt = System.currentTimeMillis()
        val chunks = router.streamText(
            reasoner.provider,
            listOf(UIMessage.user("hi")),
            TextGenerationParams(reasoner.model),
        ).toList()
        val text = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("backup answer", text)
        assertEquals(listOf("reasoner-model", "backup-model"), attempted)
        assertTrue(System.currentTimeMillis() - startedAt < 8_000L)
    }
}
