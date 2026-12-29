package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderHttpException
import me.rerere.ai.provider.ProviderResponseMetadata
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.RateLimitInfo
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Post-audit corrections (Altos 1-2): manual probes respect the same
 * per-call budget and cooldown as background probes, and a chat-only
 * recheck never erases previously verified tool evidence.
 */
class ProbeBudgetCorrectionsTest {
    private class InMemoryProbeRepo(initial: Settings) : ProbeSettingsRepository {
        @Volatile
        var current: Settings = initial
            private set

        override suspend fun read(): Settings = current

        override suspend fun update(transform: (Settings) -> Settings) {
            current = transform(current)
        }
    }

    private fun testScope() = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private fun provider(name: String, modelCount: Int): ProviderSetting.OpenAI =
        ProviderSetting.OpenAI(
            name = name,
            baseUrl = "https://$name.example.test/v1",
            apiKey = "sk-$name-secret",
            models = (1..modelCount).map { idx ->
                Model(modelId = "$name/model-$idx", chatSupported = true)
            },
        )

    private fun okStreamingFake(calls: AtomicInteger): Provider<ProviderSetting> =
        object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): TextGenerationResult = error("chat-only probe must not call generateText")

            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): Flow<StreamChunk> = flow {
                calls.incrementAndGet()
                emit(StreamChunk.TextDelta("t1", "OK"))
            }
        }

    private fun manualTask(
        provider: ProviderSetting.OpenAI,
        model: Model,
        credentialId: String,
        fingerprint: String,
    ) = ProbeTask(
        providerId = provider.id,
        credentialId = credentialId,
        modelId = model.id,
        expectedFingerprint = fingerprint,
        priority = ProbePriority.MANUAL_EXPLICIT,
        force = true,
    )

    @Test
    fun manualProbesCountAgainstProviderBudgetAndStopAtCap() = runBlocking {
        val nowMs = 100_000_000L
        val provider = provider("manualbudget", modelCount = 6)
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).withProviderTrust(provider, chat = true)
        val repo = InMemoryProbeRepo(settings)
        val calls = AtomicInteger(0)
        val scheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ okStreamingFake(calls) }, now = { nowMs }),
            limiter = InferenceActivityLimiter(now = { nowMs }),
            scope = testScope(),
            now = { nowMs },
        )
        val cred = provider.resolvedCredentials().single()
        provider.models.forEach { model ->
            scheduler.enqueue(
                manualTask(provider, model, cred.credentialId, modelCheckFingerprint(cred.provider, model)),
            )
        }

        val report = scheduler.drainOnce()
        assertEquals(MAX_STEADY_PROBES_PER_PROVIDER_PER_DAY, calls.get())
        assertEquals(4, report.executed)
        assertEquals(2, report.skippedByReason[ProbeSkipReason.BUDGET_EXHAUSTED])
        assertEquals(4, repo.current.freeRouter.probeBudget.records.size)
    }

    @Test
    fun manualProbeRespectsPersistedCredentialCooldown() = runBlocking {
        val nowMs = 110_000_000L
        val provider = provider("manualcooldown", modelCount = 1)
        val model = provider.models.single()
        val cred = provider.resolvedCredentials().single()
        val credentialCooldown = RouteQuotaState(
            providerId = provider.id,
            credentialId = cred.credentialId,
            modelId = null,
            cooldownUntil = nowMs + 120_000L,
            retryAfterUntilMs = nowMs + 120_000L,
            lastFailureClass = FailureClass.RATE_LIMIT,
            updatedAt = nowMs,
        )
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(
                automaticManagement = true,
                quotaStates = listOf(credentialCooldown),
            ),
        ).withProviderTrust(provider, chat = true)
        val repo = InMemoryProbeRepo(settings)
        val calls = AtomicInteger(0)
        val scheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ okStreamingFake(calls) }, now = { nowMs }),
            limiter = InferenceActivityLimiter(now = { nowMs }),
            scope = testScope(),
            now = { nowMs },
        )
        scheduler.enqueue(
            manualTask(provider, model, cred.credentialId, modelCheckFingerprint(cred.provider, model)),
        )

        val report = scheduler.drainOnce()
        assertEquals(0, report.executed)
        assertEquals(0, calls.get())
        assertEquals(1, report.skippedByReason[ProbeSkipReason.CREDENTIAL_OR_ROUTE_COOLDOWN])
        assertTrue(repo.current.freeRouter.probeBudget.records.isEmpty())
    }

    @Test
    fun onboardingExpansionAcrossCredentialsDefersDuringInferenceAndStaysBounded() = runBlocking {
        // The RenManager refresh tool enqueues ONBOARDING tasks for up to
        // 4 models x every consented credential; the scheduler must defer
        // them while real inference is active (the tool runs inside a turn)
        // and bound execution afterwards instead of probing directly.
        var nowMs = 115_000_000L
        val provider = ProviderSetting.OpenAI(
            name = "renmanager",
            baseUrl = "https://renmanager.example.test/v1",
            apiKey = "sk-one\nsk-two\nsk-three",
            models = (1..4).map { idx ->
                Model(modelId = "renmanager/model-$idx", chatSupported = true)
            },
        )
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).withProviderTrust(provider, chat = true)
        val repo = InMemoryProbeRepo(settings)
        val calls = AtomicInteger(0)
        val limiter = InferenceActivityLimiter(now = { nowMs })
        val scheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ okStreamingFake(calls) }, now = { nowMs }),
            limiter = limiter,
            scope = testScope(),
            now = { nowMs },
        )
        provider.resolvedCredentials().forEach { cred ->
            provider.models.forEach { model ->
                scheduler.enqueue(
                    ProbeTask(
                        providerId = provider.id,
                        credentialId = cred.credentialId,
                        modelId = model.id,
                        expectedFingerprint = modelCheckFingerprint(cred.provider, model),
                        priority = ProbePriority.ONBOARDING,
                    ),
                )
            }
        }
        assertEquals(12, scheduler.pendingCount())

        val lease = limiter.beginRealInference()
        val duringInference = scheduler.drainOnce()
        assertEquals(0, duringInference.executed)
        assertEquals(0, calls.get())
        assertEquals(12, duringInference.deferredCount)
        assertEquals(12, scheduler.pendingCount())

        limiter.endRealInference(lease)
        nowMs += POST_INFERENCE_QUIET_MS
        val afterQuiet = scheduler.drainOnce()
        assertEquals(MAX_ONBOARDING_PASSES_PER_PROVIDER, afterQuiet.executed)
        assertEquals(MAX_ONBOARDING_PASSES_PER_PROVIDER, calls.get())
        assertEquals(2, repo.current.freeRouter.probeBudget.records.size)
    }

    private fun toolFailingFake(calls: AtomicInteger, failure: () -> Exception): Provider<ProviderSetting> =
        object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): TextGenerationResult {
                calls.incrementAndGet()
                throw failure()
            }

            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): Flow<StreamChunk> = flow {
                calls.incrementAndGet()
                emit(StreamChunk.TextDelta("t1", "OK"))
            }
        }

    private fun programmingProvider(name: String, modelCount: Int): ProviderSetting.OpenAI =
        ProviderSetting.OpenAI(
            name = name,
            baseUrl = "https://$name.example.test/v1",
            apiKey = "sk-$name-secret",
            models = (1..modelCount).map { idx ->
                Model(modelId = "$name/model-$idx", chatSupported = true, contextLength = 131_072)
            },
        )

    @Test
    fun toolProbe429PersistsRouteCooldownAcrossRestartAndNeverReadsAsSuccess() = runBlocking {
        var nowMs = 130_000_000L
        val provider = programmingProvider("tool429", modelCount = 2)
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).withProviderTrust(provider, chat = true, programming = true)
        val repo = InMemoryProbeRepo(settings)
        val calls = AtomicInteger(0)
        val fake = toolFailingFake(calls) {
            ProviderHttpException(
                statusCode = 429,
                retryAfterMs = 120_000L,
                metadata = ProviderResponseMetadata(
                    httpStatus = 429,
                    rateLimit = RateLimitInfo(remainingRequests = 0, limitRequests = 30, retryAfterMs = 120_000L),
                ),
            )
        }
        val scheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ fake }, now = { nowMs }),
            limiter = InferenceActivityLimiter(now = { nowMs }),
            scope = testScope(),
            now = { nowMs },
        )
        val cred = provider.resolvedCredentials().single()
        provider.models.forEach { model ->
            scheduler.enqueue(
                ProbeTask(
                    providerId = provider.id,
                    credentialId = cred.credentialId,
                    modelId = model.id,
                    expectedFingerprint = modelCheckFingerprint(cred.provider, model),
                    priority = ProbePriority.STEADY_STATE,
                ),
            )
        }

        val report = scheduler.drainOnce()
        // Chat passed + tool stage 429 = 2 calls per model. A 429 pauses
        // only its own route, so the sibling model probes in the same
        // drain and takes its own route cooldown.
        assertEquals(4, calls.get())
        assertEquals(2, report.executed)
        assertEquals(0, report.skippedByReason[ProbeSkipReason.CREDENTIAL_OR_ROUTE_COOLDOWN] ?: 0)
        val check = repo.current.modelCheck(cred.provider, provider.models[0])!!
        assertEquals(ModelCheckStatus.OK, check.status)
        assertEquals(ModelCheckStatus.QUOTA, check.toolStatus)
        assertEquals(429, check.toolHttpStatus)
        assertEquals(120_000L, check.toolRetryAfterMs)
        // Persisted cooldown is route/model-scoped: no credential-wide
        // (modelId == null) record is created by a 429.
        assertTrue(
            repo.current.freeRouter.quotaStates.none {
                it.providerId == provider.id && it.credentialId == cred.credentialId && it.modelId == null
            },
        )
        val routeQuota = repo.current.freeRouter.quotaStates.single {
            it.providerId == provider.id && it.credentialId == cred.credentialId &&
                it.modelId == provider.models[0].id
        }
        assertEquals(nowMs + 120_000L, routeQuota.cooldownUntil)
        assertEquals(nowMs + 120_000L, routeQuota.retryAfterUntilMs)
        assertEquals(FailureClass.RATE_LIMIT, routeQuota.lastFailureClass)

        // Restart with a fresh limiter/scheduler: each route keeps only
        // its own persisted cooldown; neither binds the credential.
        val restarted = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ fake }, now = { nowMs }),
            limiter = InferenceActivityLimiter(now = { nowMs }),
            scope = testScope(),
            now = { nowMs },
        )
        restarted.enqueue(
            ProbeTask(
                providerId = provider.id,
                credentialId = cred.credentialId,
                modelId = provider.models[1].id,
                expectedFingerprint = modelCheckFingerprint(cred.provider, provider.models[1]),
                priority = ProbePriority.STEADY_STATE,
                force = true,
                includeToolProbe = false,
            ),
        )
        assertEquals(0, restarted.drainOnce().executed)
        assertEquals(4, calls.get())

        // The route that took the 429 stays in cooldown across the restart
        // until Retry-After expires, then it can be probed again.
        restarted.enqueue(
            ProbeTask(
                providerId = provider.id,
                credentialId = cred.credentialId,
                modelId = provider.models[0].id,
                expectedFingerprint = modelCheckFingerprint(cred.provider, provider.models[0]),
                priority = ProbePriority.STEADY_STATE,
                force = true,
                includeToolProbe = false,
            ),
        )
        assertEquals(0, restarted.drainOnce().executed)
        assertEquals(4, calls.get())
        // Past Retry-After and past the daily probe-budget window (the two
        // sibling probes consumed the provider's steady cap).
        nowMs += 24L * 60L * 60L * 1_000L
        restarted.enqueue(
            ProbeTask(
                providerId = provider.id,
                credentialId = cred.credentialId,
                modelId = provider.models[0].id,
                expectedFingerprint = modelCheckFingerprint(cred.provider, provider.models[0]),
                priority = ProbePriority.STEADY_STATE,
                force = true,
                includeToolProbe = false,
            ),
        )
        val recovery = restarted.drainOnce()
        assertEquals("skipped=${recovery.skippedByReason}", 1, recovery.executed)
        assertEquals(5, calls.get())
    }

    @Test
    fun toolProbe401PersistsCredentialCooldownAndBlocksSiblingModels() = runBlocking {
        val nowMs = 140_000_000L
        val provider = programmingProvider("tool401", modelCount = 2)
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).withProviderTrust(provider, chat = true, programming = true)
        val repo = InMemoryProbeRepo(settings)
        val calls = AtomicInteger(0)
        val fake = toolFailingFake(calls) { ProviderHttpException(401) }
        val scheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ fake }, now = { nowMs }),
            limiter = InferenceActivityLimiter(now = { nowMs }),
            scope = testScope(),
            now = { nowMs },
        )
        val cred = provider.resolvedCredentials().single()
        provider.models.forEach { model ->
            scheduler.enqueue(
                ProbeTask(
                    providerId = provider.id,
                    credentialId = cred.credentialId,
                    modelId = model.id,
                    expectedFingerprint = modelCheckFingerprint(cred.provider, model),
                    priority = ProbePriority.STEADY_STATE,
                ),
            )
        }

        val report = scheduler.drainOnce()
        assertEquals(2, calls.get())
        assertEquals(1, report.executed)
        assertEquals(1, report.skippedByReason[ProbeSkipReason.CREDENTIAL_OR_ROUTE_COOLDOWN])
        val check = repo.current.modelCheck(cred.provider, provider.models[0])!!
        assertEquals(ModelCheckStatus.AUTH_ERROR, check.toolStatus)
        val credentialQuota = repo.current.freeRouter.quotaStates.single {
            it.providerId == provider.id && it.credentialId == cred.credentialId && it.modelId == null
        }
        assertEquals(nowMs + 15 * 60_000L, credentialQuota.cooldownUntil)
        assertEquals(FailureClass.AUTH, credentialQuota.lastFailureClass)
    }

    @Test
    fun reasoningInconclusivePreservesOkCheckAndDoesNotForceReprobe() = runBlocking {
        val nowMs = 150_000_000L
        val provider = programmingProvider("inconclusive", modelCount = 1)
        val model = provider.models.single()
        val cred = provider.resolvedCredentials().single()
        val oldOkCheck = ModelCheck(
            providerId = provider.id,
            modelId = model.id,
            fingerprint = modelCheckFingerprint(cred.provider, model),
            checkedAt = nowMs - CHECK_VALIDITY_MS - 60_000L,
            durationMs = 100L,
            status = ModelCheckStatus.OK,
            toolsVerified = true,
            toolStatus = ModelCheckStatus.OK,
            credentialId = cred.credentialId,
            toolLevel = ToolCapabilityLevel.AGENT,
            toolVerifiedAt = nowMs - CHECK_VALIDITY_MS - 60_000L,
            agentToolStatus = ModelCheckStatus.OK,
        )
        val inconclusiveRecheck = oldOkCheck.copy(
            checkedAt = nowMs,
            status = ModelCheckStatus.INCONCLUSIVE,
            toolsVerified = false,
            toolStatus = null,
            toolLevel = ToolCapabilityLevel.NONE,
            toolVerifiedAt = 0L,
            agentToolStatus = null,
        )
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).withProviderTrust(provider, chat = true, programming = true).recordModelCheck(oldOkCheck).recordModelCheck(inconclusiveRecheck)

        val recorded = settings.modelCheck(cred.provider, model)!!
        assertEquals(ModelCheckStatus.OK, recorded.status)
        assertEquals(oldOkCheck.checkedAt, recorded.checkedAt)
        assertEquals(ToolCapabilityLevel.AGENT, recorded.toolLevel)
        assertEquals(nowMs, recorded.lastInconclusiveAt)
        assertTrue(recorded.hasFreshOkCheck(nowMs + 60_000L))

        // Neither candidate selection nor the scheduler forces a paid
        // re-probe off the back of the inconclusive result.
        val currentProvider = settings.providers.single()
        assertTrue(
            settings.providerProbeCandidates(
                provider = currentProvider,
                force = false,
                now = nowMs + 60_000L,
                requireAutomaticManagement = true,
            ).isEmpty(),
        )
        val repo = InMemoryProbeRepo(settings)
        val calls = AtomicInteger(0)
        val scheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ okStreamingFake(calls) }, now = { nowMs + 60_000L }),
            limiter = InferenceActivityLimiter(now = { nowMs + 60_000L }),
            scope = testScope(),
            now = { nowMs + 60_000L },
        )
        val currentCred = currentProvider.resolvedCredentials().single()
        val currentModel = currentProvider.models.single()
        scheduler.enqueue(
            ProbeTask(
                providerId = currentProvider.id,
                credentialId = currentCred.credentialId,
                modelId = currentModel.id,
                expectedFingerprint = modelCheckFingerprint(currentCred.provider, currentModel),
                priority = ProbePriority.STEADY_STATE,
            ),
        )
        val report = scheduler.drainOnce()
        assertEquals(0, report.executed)
        assertEquals(0, calls.get())
        assertEquals(1, report.skippedByReason[ProbeSkipReason.ALREADY_FRESH])
    }

    @Test
    fun probeCedesBeforeToolStageWhenRealInferenceStartsMidProbe() = runBlocking {
        val nowMs = 160_000_000L
        val provider = programmingProvider("cede", modelCount = 1)
        val model = provider.models.single()
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).withProviderTrust(provider, chat = true, programming = true)
        val repo = InMemoryProbeRepo(settings)
        val limiter = InferenceActivityLimiter(now = { nowMs })
        val generateCalls = AtomicInteger(0)
        var inferenceLease = 0L
        val fake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): TextGenerationResult {
                generateCalls.incrementAndGet()
                error("tool stage must cede once real inference is active")
            }

            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): Flow<StreamChunk> = flow {
                // Real inference starts while the chat probe is in flight.
                inferenceLease = limiter.beginRealInference()
                emit(StreamChunk.TextDelta("t1", "OK"))
            }
        }
        val scheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ fake }, now = { nowMs }),
            limiter = limiter,
            scope = testScope(),
            now = { nowMs },
        )
        val cred = provider.resolvedCredentials().single()
        scheduler.enqueue(
            ProbeTask(
                providerId = provider.id,
                credentialId = cred.credentialId,
                modelId = model.id,
                expectedFingerprint = modelCheckFingerprint(cred.provider, model),
                priority = ProbePriority.STEADY_STATE,
            ),
        )

        val report = scheduler.drainOnce()
        limiter.endRealInference(inferenceLease)
        assertEquals(1, report.executed)
        assertEquals(0, generateCalls.get())
        // Only the chat call was spent; the ceded tool stage spent nothing.
        assertEquals(1, repo.current.freeRouter.probeBudget.records.size)
        val check = repo.current.modelCheck(cred.provider, model)!!
        assertEquals(ModelCheckStatus.OK, check.status)
        assertTrue(check.toolStatus == null)
    }

    @Test
    fun auxiliaryInferenceTrackingProviderHoldsLeaseAndQuietWindow() = runBlocking {
        var nowMs = 170_000_000L
        val provider = provider("auxiliary", modelCount = 1)
        val model = provider.models.single()
        val limiter = InferenceActivityLimiter(now = { nowMs })
        var activeDuringCall = false
        val fake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): TextGenerationResult {
                activeDuringCall = limiter.isInferenceActiveOrCoolingDown(nowMs)
                return TextGenerationResult(
                    "r1",
                    model.modelId,
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Text("title")),
                    ),
                )
            }

            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): Flow<StreamChunk> = flow { emit(StreamChunk.TextDelta("t1", "OK")) }
        }
        val tracked = InferenceTrackingProvider(fake, limiter)
        tracked.generateText(provider, listOf(UIMessage.user("hi")), TextGenerationParams(model))
        assertTrue("auxiliary call must hold the shared inference lease", activeDuringCall)
        assertEquals(0, limiter.activeInferenceCount())
        assertTrue(limiter.isInferenceActiveOrCoolingDown(nowMs + 1_000L))
        nowMs += POST_INFERENCE_QUIET_MS
        assertTrue(!limiter.isInferenceActiveOrCoolingDown(nowMs))
    }

    @Test
    fun chatOnlyRecheckPreservesPreviouslyVerifiedToolLevel() {
        val nowMs = 120_000_000L
        val provider = ProviderSetting.OpenAI(
            name = "preserve",
            baseUrl = "https://preserve.example.test/v1",
            apiKey = "sk-preserve-secret",
            models = listOf(
                Model(modelId = "preserve/model-1", chatSupported = true, contextLength = 131_072),
            ),
        )
        val model = provider.models.single()
        val cred = provider.resolvedCredentials().single()
        val agentCheck = ModelCheck(
            providerId = provider.id,
            modelId = model.id,
            fingerprint = modelCheckFingerprint(cred.provider, model),
            checkedAt = nowMs,
            durationMs = 100L,
            status = ModelCheckStatus.OK,
            toolsVerified = true,
            toolStatus = ModelCheckStatus.OK,
            credentialId = cred.credentialId,
            toolLevel = ToolCapabilityLevel.AGENT,
            toolVerifiedAt = nowMs,
            agentToolStatus = ModelCheckStatus.OK,
        )
        val chatOnlyRecheck = agentCheck.copy(
            checkedAt = nowMs + 60_000L,
            toolsVerified = false,
            toolStatus = null,
            toolLevel = ToolCapabilityLevel.NONE,
            toolVerifiedAt = 0L,
            agentToolStatus = null,
        )
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).recordModelCheck(agentCheck).recordModelCheck(chatOnlyRecheck)

        val recorded = settings.modelCheck(cred.provider, model)!!
        assertEquals(ModelCheckStatus.OK, recorded.status)
        assertEquals(nowMs + 60_000L, recorded.checkedAt)
        assertEquals(ToolCapabilityLevel.AGENT, recorded.toolLevel)
        assertEquals(nowMs, recorded.toolVerifiedAt)
        assertTrue(recorded.toolsVerified)
    }
}
