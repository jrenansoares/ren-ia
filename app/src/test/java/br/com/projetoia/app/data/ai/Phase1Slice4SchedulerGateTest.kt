package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.*
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class Phase1Slice4SchedulerGateTest {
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

    private fun openAiProvider(
        name: String,
        apiKey: String = "sk-$name-secret",
        baseUrl: String = "https://$name.example.test/v1",
        modelCount: Int = 5,
        pricing: ModelPricing? = null,
    ): ProviderSetting.OpenAI {
        val models = (1..modelCount).map { idx ->
            Model(
                modelId = "$name/model-$idx",
                chatSupported = true,
                pricing = pricing,
            )
        }
        return ProviderSetting.OpenAI(
            name = name,
            baseUrl = baseUrl,
            apiKey = apiKey,
            models = models,
        )
    }

    private fun fakeStreamingProvider(
        onStream: suspend (ProviderSetting, TextGenerationParams) -> Flow<StreamChunk>,
    ): Provider<ProviderSetting> = object : Provider<ProviderSetting> {
        override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
        override suspend fun generateText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): TextGenerationResult = error("unused in chat-only streaming probe")

        override suspend fun streamText(
            providerSetting: ProviderSetting,
            messages: List<UIMessage>,
            params: TextGenerationParams,
        ): Flow<StreamChunk> = onStream(providerSetting, params)
    }

    // -------------------------------------------------------------------------
    // GATE 1: Onboarding call count (bounded, stops early, never dozens)
    // -------------------------------------------------------------------------
    @Test
    fun gateOnboardingIsBoundedAndStopsEarlyEvenWithLargeCatalog() = runBlocking {
        var nowMs = 1_000_000L
        val largeProvider = openAiProvider("onboard-ok", modelCount = 40)
        val settings = Settings(
            providers = listOf(largeProvider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).authorizeProviderRouting(largeProvider)
        val repo = InMemoryProbeRepo(settings)
        val limiter = InferenceActivityLimiter(now = { nowMs })
        val callsOk = AtomicInteger(0)
        val fakeOk = fakeStreamingProvider { _, _ ->
            flow {
                callsOk.incrementAndGet()
                emit(StreamChunk.TextDelta("t1", "OK"))
            }
        }
        val schedulerOk = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ fakeOk }, now = { nowMs }),
            limiter = limiter,
            scope = testScope(),
            now = { nowMs },
        )

        // Even if all 40 models are enqueued for onboarding, stops after 2 passing routes (never dozens).
        val cred = largeProvider.resolvedCredentials().single()
        largeProvider.models.forEach { model ->
            schedulerOk.enqueue(
                ProbeTask(
                    providerId = largeProvider.id,
                    credentialId = cred.credentialId,
                    modelId = model.id,
                    expectedFingerprint = modelCheckFingerprint(cred.provider, model),
                    priority = ProbePriority.ONBOARDING,
                ),
            )
        }
        val reportOk = schedulerOk.drainOnce()
        assertEquals(MAX_ONBOARDING_PASSES_PER_PROVIDER, callsOk.get())
        assertEquals(2, reportOk.executed)
        assertEquals(2, reportOk.passed)
        assertTrue((reportOk.skippedByReason[ProbeSkipReason.ONBOARDING_TARGET_MET] ?: 0) > 0)

        // When onboarding probes fail, cap strictly at MAX_ONBOARDING_PROBES_PER_PROVIDER (4), never dozens.
        val failingProvider = openAiProvider("onboard-fail", modelCount = 40)
        val failSettings = Settings(
            providers = listOf(failingProvider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).authorizeProviderRouting(failingProvider)
        val failRepo = InMemoryProbeRepo(failSettings)
        val callsFail = AtomicInteger(0)
        val fakeFail = fakeStreamingProvider { _, _ ->
            flow {
                callsFail.incrementAndGet()
                throw IOException("temporary 503")
            }
        }
        val schedulerFail = ProbeScheduler(
            settingsRepo = failRepo,
            probe = ModelProbe({ fakeFail }, now = { nowMs }),
            limiter = InferenceActivityLimiter(now = { nowMs }),
            scope = testScope(),
            now = { nowMs },
        )
        val failCred = failingProvider.resolvedCredentials().single()
        failingProvider.models.forEach { model ->
            schedulerFail.enqueue(
                ProbeTask(
                    providerId = failingProvider.id,
                    credentialId = failCred.credentialId,
                    modelId = model.id,
                    expectedFingerprint = modelCheckFingerprint(failCred.provider, model),
                    priority = ProbePriority.ONBOARDING,
                ),
            )
        }
        val reportFail = schedulerFail.drainOnce()
        assertEquals(MAX_ONBOARDING_PROBES_PER_PROVIDER, callsFail.get())
        assertEquals(4, reportFail.executed)
        assertEquals(0, reportFail.passed)
    }

    // -------------------------------------------------------------------------
    // GATE 2: Permanent regime budget (4/provider/day, 12/day total, persists)
    // -------------------------------------------------------------------------
    @Test
    fun gateSteadyStateEnforces4PerProviderAnd12TotalPerDayAndResetsAfter24h() = runBlocking {
        var nowMs = 10_000_000L
        val providers = (1..5).map { idx -> openAiProvider("prov-$idx", modelCount = 10) }
        var settings = Settings(
            providers = providers,
            freeRouter = FreeRouterSettings(automaticManagement = true),
        )
        providers.forEach { settings = settings.authorizeProviderRouting(it) }
        val repo = InMemoryProbeRepo(settings)
        val limiter = InferenceActivityLimiter(now = { nowMs })
        val callsByProvider = mutableMapOf<Uuid, Int>()
        val fake = fakeStreamingProvider { setting, _ ->
            flow {
                callsByProvider[setting.id] = (callsByProvider[setting.id] ?: 0) + 1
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

        providers.forEach { p ->
            val cred = p.resolvedCredentials().single()
            p.models.forEach { m ->
                scheduler.enqueue(
                    ProbeTask(
                        providerId = p.id,
                        credentialId = cred.credentialId,
                        modelId = m.id,
                        expectedFingerprint = modelCheckFingerprint(cred.provider, m),
                        priority = ProbePriority.STEADY_STATE,
                    ),
                )
            }
        }

        val report1 = scheduler.drainOnce()
        assertEquals(MAX_STEADY_PROBES_TOTAL_PER_DAY, report1.executed)
        assertEquals(12, callsByProvider.values.sum())
        assertTrue(callsByProvider.values.all { it <= MAX_STEADY_PROBES_PER_PROVIDER_PER_DAY })
        assertEquals(38, report1.skippedByReason[ProbeSkipReason.BUDGET_EXHAUSTED])

        // Simulate app restart with a fresh ProbeScheduler within the same 24h window: 0 new calls allowed.
        val restartedScheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ fake }, now = { nowMs }),
            limiter = InferenceActivityLimiter(now = { nowMs }),
            scope = testScope(),
            now = { nowMs },
        )
        val p1 = providers.first()
        val p1Cred = p1.resolvedCredentials().single()
        restartedScheduler.enqueue(
            ProbeTask(
                providerId = p1.id,
                credentialId = p1Cred.credentialId,
                modelId = p1.models.last().id,
                expectedFingerprint = modelCheckFingerprint(p1Cred.provider, p1.models.last()),
                priority = ProbePriority.STEADY_STATE,
                force = true,
            ),
        )
        val reportSameDay = restartedScheduler.drainOnce()
        assertEquals(0, reportSameDay.executed)
        assertEquals(1, reportSameDay.skippedByReason[ProbeSkipReason.BUDGET_EXHAUSTED])

        // Advance past 24h window -> budget resets and probes can execute again.
        nowMs += PROBE_BUDGET_WINDOW_MS + 1_000L
        restartedScheduler.enqueue(
            ProbeTask(
                providerId = p1.id,
                credentialId = p1Cred.credentialId,
                modelId = p1.models.last().id,
                expectedFingerprint = modelCheckFingerprint(p1Cred.provider, p1.models.last()),
                priority = ProbePriority.STEADY_STATE,
                force = true,
            ),
        )
        val reportNextDay = restartedScheduler.drainOnce()
        assertEquals(1, reportNextDay.executed)
        assertEquals(13, callsByProvider.values.sum())
    }

    // -------------------------------------------------------------------------
    // GATE 3: HTTP 429 with Retry-After stops further probes on rate-limited credential
    // -------------------------------------------------------------------------
    @Test
    fun gateHttp429RespectsRetryAfterAndStopsCascadingCallsOnThatCredential() = runBlocking {
        var nowMs = 20_000_000L
        val limitedProvider = openAiProvider("limited", modelCount = 5)
        val healthyProvider = openAiProvider("healthy", modelCount = 2)
        val settings = Settings(
            providers = listOf(limitedProvider, healthyProvider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).authorizeProviderRouting(limitedProvider).authorizeProviderRouting(healthyProvider)

        val repo = InMemoryProbeRepo(settings)
        val limiter = InferenceActivityLimiter(now = { nowMs })
        val limitedCalls = AtomicInteger(0)
        val healthyCalls = AtomicInteger(0)
        var return429 = true

        val fake = fakeStreamingProvider { setting, _ ->
            flow {
                if (setting.id == limitedProvider.id) {
                    limitedCalls.incrementAndGet()
                    if (return429) {
                        throw ProviderHttpException(
                            statusCode = 429,
                            retryAfterMs = 120_000L,
                            metadata = ProviderResponseMetadata(
                                httpStatus = 429,
                                rateLimit = RateLimitInfo(remainingRequests = 0, limitRequests = 30, retryAfterMs = 120_000L),
                            ),
                        )
                    }
                } else {
                    healthyCalls.incrementAndGet()
                }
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

        listOf(limitedProvider, healthyProvider).forEach { p ->
            val cred = p.resolvedCredentials().single()
            p.models.forEach { m ->
                scheduler.enqueue(
                    ProbeTask(
                        providerId = p.id,
                        credentialId = cred.credentialId,
                        modelId = m.id,
                        expectedFingerprint = modelCheckFingerprint(cred.provider, m),
                        priority = ProbePriority.STEADY_STATE,
                    ),
                )
            }
        }

        val report = scheduler.drainOnce()
        assertEquals("429 must stop further probes on the same credential after 1 call", 1, limitedCalls.get())
        assertEquals("Healthy second provider must still execute normally", 2, healthyCalls.get())
        assertEquals(3, report.executed)
        assertEquals(4, report.skippedByReason[ProbeSkipReason.CREDENTIAL_OR_ROUTE_COOLDOWN])

        // Still blocked 1ms before Retry-After expires.
        nowMs += 119_999L
        val limCred = limitedProvider.resolvedCredentials().single()
        scheduler.enqueue(
            ProbeTask(
                providerId = limitedProvider.id,
                credentialId = limCred.credentialId,
                modelId = limitedProvider.models.first().id,
                expectedFingerprint = modelCheckFingerprint(limCred.provider, limitedProvider.models.first()),
                priority = ProbePriority.RECOVERY,
            ),
        )
        assertEquals(0, scheduler.drainOnce().executed)
        assertEquals(1, limitedCalls.get())

        // Retry-After elapsed -> allowed to recover.
        nowMs += 1L
        return429 = false
        scheduler.enqueue(
            ProbeTask(
                providerId = limitedProvider.id,
                credentialId = limCred.credentialId,
                modelId = limitedProvider.models.first().id,
                expectedFingerprint = modelCheckFingerprint(limCred.provider, limitedProvider.models.first()),
                priority = ProbePriority.RECOVERY,
            ),
        )
        assertEquals(1, scheduler.drainOnce().executed)
        assertEquals(2, limitedCalls.get())
    }

    // -------------------------------------------------------------------------
    // GATE 4: HTTP 401 blocks only the rejected credential with 0 extra calls
    // -------------------------------------------------------------------------
    @Test
    fun gateHttp401StopsFailingCredentialAfterOneCallWhileSiblingKeySucceeds() = runBlocking {
        val nowMs = 30_000_000L
        val multiKeyProvider = openAiProvider(
            name = "multikey",
            apiKey = "sk-bad-key-1\nsk-good-key-2",
            modelCount = 3,
        )
        val settings = Settings(
            providers = listOf(multiKeyProvider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).authorizeProviderRouting(multiKeyProvider)
        val creds = multiKeyProvider.resolvedCredentials()
        assertEquals(2, creds.size)

        val repo = InMemoryProbeRepo(settings)
        val limiter = InferenceActivityLimiter(now = { nowMs })
        val badKeyCalls = AtomicInteger(0)
        val goodKeyCalls = AtomicInteger(0)

        val fake = fakeStreamingProvider { setting, _ ->
            val apiKey = (setting as ProviderSetting.OpenAI).apiKey
            flow {
                if (apiKey == "sk-bad-key-1") {
                    badKeyCalls.incrementAndGet()
                    throw ProviderHttpException(401)
                } else {
                    goodKeyCalls.incrementAndGet()
                    emit(StreamChunk.TextDelta("t1", "OK"))
                }
            }
        }

        val scheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ fake }, now = { nowMs }),
            limiter = limiter,
            scope = testScope(),
            now = { nowMs },
        )

        creds.forEach { cred ->
            multiKeyProvider.models.forEach { model ->
                scheduler.enqueue(
                    ProbeTask(
                        providerId = multiKeyProvider.id,
                        credentialId = cred.credentialId,
                        modelId = model.id,
                        expectedFingerprint = modelCheckFingerprint(cred.provider, model),
                        priority = ProbePriority.STEADY_STATE,
                    ),
                )
            }
        }

        val report = scheduler.drainOnce()
        assertEquals("Bad key must stop after 1 failed 401 call", 1, badKeyCalls.get())
        assertEquals("Sibling good key runs up to remaining provider budget (3)", 3, goodKeyCalls.get())
        assertEquals(4, report.executed)
        assertEquals(2, report.skippedByReason[ProbeSkipReason.CREDENTIAL_OR_ROUTE_COOLDOWN])

        // Secrets must never appear in persisted telemetry or budget state.
        val encoded = Json.encodeToString(repo.current.freeRouter)
        assertFalse(encoded.contains("sk-bad-key-1"))
        assertFalse(encoded.contains("sk-good-key-2"))
    }

    // -------------------------------------------------------------------------
    // GATE 5: Simultaneous real inference + 30s quiet window
    // -------------------------------------------------------------------------
    @Test
    fun gateProbesNeverRunDuringSimultaneousRealInferenceNorWithin30SecondsAfter() = runBlocking {
        var nowMs = 40_000_000L
        val provider = openAiProvider("chatprov", modelCount = 2)
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).authorizeProviderRouting(provider)
        val cred = provider.resolvedCredentials().single()
        val repo = InMemoryProbeRepo(settings)
        val limiter = InferenceActivityLimiter(now = { nowMs })
        val probeCalls = AtomicInteger(0)

        val inferenceStarted = CompletableDeferred<Unit>()
        val allowInferenceToFinish = CompletableDeferred<Unit>()

        val chatProvider = fakeStreamingProvider { _, _ ->
            flow {
                inferenceStarted.complete(Unit)
                allowInferenceToFinish.await()
                emit(StreamChunk.TextDelta("t1", "real user reply"))
                emit(StreamChunk.Finish(finishReason = "stop"))
            }
        }
        val probeProvider = fakeStreamingProvider { _, _ ->
            flow {
                probeCalls.incrementAndGet()
                emit(StreamChunk.TextDelta("t1", "OK"))
            }
        }

        val router = FreeRoutingProvider(
            resolve = { chatProvider },
            candidates = listOf(FreeRoute(cred.provider, provider.models.first(), credentialId = cred.credentialId)),
            status = MutableStateFlow(null),
            inferenceLimiter = limiter,
        )
        val scheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ probeProvider }, now = { nowMs }),
            limiter = limiter,
            scope = testScope(),
            now = { nowMs },
        )

        scheduler.enqueue(
            ProbeTask(
                providerId = provider.id,
                credentialId = cred.credentialId,
                modelId = provider.models.last().id,
                expectedFingerprint = modelCheckFingerprint(cred.provider, provider.models.last()),
                priority = ProbePriority.STEADY_STATE,
            ),
        )

        // Launch real chat streaming inference concurrently.
        val chatJob = async(Dispatchers.Default) {
            router.streamText(cred.provider, listOf(UIMessage.user("hello")), TextGenerationParams(provider.models.first())).toList()
        }
        inferenceStarted.await()

        // While real inference is active: 0 probe calls, task stays deferred.
        val duringReport = scheduler.drainOnce()
        assertEquals(0, probeCalls.get())
        assertEquals(0, duringReport.executed)
        assertEquals(1, duringReport.skippedByReason[ProbeSkipReason.INFERENCE_ACTIVE_OR_QUIET])
        assertEquals(1, scheduler.pendingCount())

        // Finish real inference at nowMs.
        allowInferenceToFinish.complete(Unit)
        chatJob.await()
        assertEquals(0, limiter.activeInferenceCount())

        // At +15s and +29.999s after real inference: STILL 0 probe calls.
        nowMs += 15_000L
        assertEquals(0, scheduler.drainOnce().executed)
        assertEquals(0, probeCalls.get())

        nowMs += 14_999L
        assertEquals(0, scheduler.drainOnce().executed)
        assertEquals(0, probeCalls.get())

        // At exactly +30s after real inference: deferred probe executes.
        nowMs += 1L
        val afterQuiet = scheduler.drainOnce()
        assertEquals(1, afterQuiet.executed)
        assertEquals(1, probeCalls.get())
        assertEquals(0, scheduler.pendingCount())
    }

    // -------------------------------------------------------------------------
    // Additional 1.4 acceptances: priority order, quota reserve, pause/resume,
    // and pre-probe consent/price recheck
    // -------------------------------------------------------------------------
    @Test
    fun singlePriorityQueueExecutesInStrictPriorityOrder() = runBlocking {
        val nowMs = 50_000_000L
        val provider = openAiProvider("prio", modelCount = 4)
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).authorizeProviderRouting(provider)
        val cred = provider.resolvedCredentials().single()
        val repo = InMemoryProbeRepo(settings)
        val executionOrder = mutableListOf<String>()

        val fake = fakeStreamingProvider { _, params ->
            flow {
                executionOrder += params.model.modelId
                emit(StreamChunk.TextDelta("t1", "OK"))
            }
        }
        val scheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ fake }, now = { nowMs }),
            limiter = InferenceActivityLimiter(now = { nowMs }),
            scope = testScope(),
            now = { nowMs },
        )

        // Enqueue in reverse priority order: STEADY_STATE -> RECOVERY -> ONBOARDING -> MANUAL_EXPLICIT
        val mSteady = provider.models[0]
        val mRecovery = provider.models[1]
        val mOnboarding = provider.models[2]
        val mManual = provider.models[3]
        scheduler.enqueue(ProbeTask(provider.id, cred.credentialId, mSteady.id, modelCheckFingerprint(cred.provider, mSteady), ProbePriority.STEADY_STATE))
        scheduler.enqueue(ProbeTask(provider.id, cred.credentialId, mRecovery.id, modelCheckFingerprint(cred.provider, mRecovery), ProbePriority.RECOVERY))
        scheduler.enqueue(ProbeTask(provider.id, cred.credentialId, mOnboarding.id, modelCheckFingerprint(cred.provider, mOnboarding), ProbePriority.ONBOARDING))
        scheduler.enqueue(ProbeTask(provider.id, cred.credentialId, mManual.id, modelCheckFingerprint(cred.provider, mManual), ProbePriority.MANUAL_EXPLICIT))

        val report = scheduler.drainOnce()
        assertEquals(4, report.executed)
        assertEquals(
            listOf(mManual.modelId, mOnboarding.modelId, mRecovery.modelId, mSteady.modelId),
            executionOrder,
        )
    }

    @Test
    fun knownQuotaReserveBlocksBackgroundProbesUntilResetWindowExpires() = runBlocking {
        var nowMs = 60_000_000L
        val provider = openAiProvider("quota", modelCount = 1)
        val model = provider.models.single()
        val cred = provider.resolvedCredentials().single()
        val lowQuota = RouteQuotaState(
            providerId = provider.id,
            credentialId = cred.credentialId,
            modelId = model.id,
            remainingRequests = 2L,
            limitRequests = 20L,
            resetRequestsAtMs = nowMs + 60_000L,
            updatedAt = nowMs,
        )
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true, quotaStates = listOf(lowQuota)),
        ).authorizeProviderRouting(provider)
        val repo = InMemoryProbeRepo(settings)
        val calls = AtomicInteger(0)
        val fake = fakeStreamingProvider { _, _ -> flow { calls.incrementAndGet(); emit(StreamChunk.TextDelta("t1", "OK")) } }
        val scheduler = ProbeScheduler(repo, ModelProbe({ fake }, now = { nowMs }), InferenceActivityLimiter { nowMs }, testScope(), { nowMs })

        scheduler.enqueue(ProbeTask(provider.id, cred.credentialId, model.id, modelCheckFingerprint(cred.provider, model), ProbePriority.STEADY_STATE))
        val blocked = scheduler.drainOnce()
        assertEquals(0, blocked.executed)
        assertEquals(0, calls.get())
        assertEquals(1, blocked.skippedByReason[ProbeSkipReason.QUOTA_RESERVE_LOW])

        // Once the reset window passes, probe is allowed again.
        nowMs += 60_001L
        scheduler.enqueue(ProbeTask(provider.id, cred.credentialId, model.id, modelCheckFingerprint(cred.provider, model), ProbePriority.STEADY_STATE))
        val afterReset = scheduler.drainOnce()
        assertEquals(1, afterReset.executed)
        assertEquals(1, calls.get())
    }

    @Test
    fun pauseAndResumeReevaluationPersistsStateAndDefersBackgroundProbes() = runBlocking {
        val nowMs = 70_000_000L
        val provider = openAiProvider("pausable", modelCount = 1)
        val model = provider.models.single()
        val cred = provider.resolvedCredentials().single()
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).authorizeProviderRouting(provider)
        val repo = InMemoryProbeRepo(settings)
        val calls = AtomicInteger(0)
        val fake = fakeStreamingProvider { _, _ -> flow { calls.incrementAndGet(); emit(StreamChunk.TextDelta("t1", "OK")) } }
        val scheduler = ProbeScheduler(repo, ModelProbe({ fake }, now = { nowMs }), InferenceActivityLimiter { nowMs }, testScope(), { nowMs })

        scheduler.enqueue(ProbeTask(provider.id, cred.credentialId, model.id, modelCheckFingerprint(cred.provider, model), ProbePriority.STEADY_STATE))
        scheduler.pauseReevaluation()
        assertTrue(repo.current.freeRouter.probesPaused)

        val pausedReport = scheduler.drainOnce()
        assertEquals(0, pausedReport.executed)
        assertEquals(0, calls.get())
        assertEquals(1, pausedReport.skippedByReason[ProbeSkipReason.PAUSED])
        assertEquals(1, scheduler.pendingCount())

        scheduler.resumeReevaluation()
        assertFalse(repo.current.freeRouter.probesPaused)
        val resumedReport = scheduler.drainOnce()
        assertEquals(1, resumedReport.executed)
        assertEquals(1, calls.get())
    }

    @Test
    fun rechecksProbeConsentAndZeroPriceImmediatelyBeforeEveryProbe() = runBlocking {
        val nowMs = 80_000_000L
        val consentedProvider = openAiProvider("consented", modelCount = 1)
        val consentedModel = consentedProvider.models.single()
        val openRouterProvider = openAiProvider(
            name = "openrouter",
            baseUrl = "https://openrouter.ai/api/v1",
            modelCount = 1,
            pricing = ModelPricing(prompt = "0", completion = "0"),
        )
        val orModel = openRouterProvider.models.single()

        val settings = Settings(
            providers = listOf(consentedProvider, openRouterProvider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).authorizeProviderProbes(consentedProvider)

        val repo = InMemoryProbeRepo(settings)
        val calls = AtomicInteger(0)
        val fake = fakeStreamingProvider { _, _ -> flow { calls.incrementAndGet(); emit(StreamChunk.TextDelta("t1", "OK")) } }
        val scheduler = ProbeScheduler(repo, ModelProbe({ fake }, now = { nowMs }), InferenceActivityLimiter { nowMs }, testScope(), { nowMs })

        val cCred = consentedProvider.resolvedCredentials().single()
        val orCred = openRouterProvider.resolvedCredentials().single()
        scheduler.enqueue(ProbeTask(consentedProvider.id, cCred.credentialId, consentedModel.id, modelCheckFingerprint(cCred.provider, consentedModel), ProbePriority.STEADY_STATE))
        scheduler.enqueue(ProbeTask(openRouterProvider.id, orCred.credentialId, orModel.id, modelCheckFingerprint(orCred.provider, orModel), ProbePriority.STEADY_STATE))

        // After enqueueing, revoke PROBE consent on consentedProvider AND mutate OpenRouter catalog pricing to positive!
        repo.update { current ->
            val revoked = current.revokeConsent(consentedProvider, consentedModel, ConsentScope.PROBE)
            revoked.copy(
                providers = revoked.providers.map { p ->
                    if (p.id == openRouterProvider.id) {
                        p.copyProvider(
                            models = p.models.map { m ->
                                m.copy(pricing = ModelPricing(prompt = "0.000001", completion = "0.000002"))
                            },
                        )
                    } else p
                },
            )
        }

        val report = scheduler.drainOnce()
        assertEquals(0, calls.get())
        assertEquals(0, report.executed)
        assertEquals(2, report.skippedByReason[ProbeSkipReason.CONSENT_OR_PRICE_BLOCKED])
    }
}
