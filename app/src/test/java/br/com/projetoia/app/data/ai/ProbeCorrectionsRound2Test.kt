package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderHttpException
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reviewer round on the probe corrections: deferred manual batch completion,
 * tool-stage auth/quota never counting as a pass, RenManager drain scope,
 * gate exceptions, and coherent preserved tool evidence.
 */
class ProbeCorrectionsRound2Test {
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

    private fun provider(
        name: String,
        modelCount: Int,
        apiKey: String = "sk-$name-secret",
        contextLength: Int? = null,
    ): ProviderSetting.OpenAI = ProviderSetting.OpenAI(
        name = name,
        baseUrl = "https://$name.example.test/v1",
        apiKey = apiKey,
        models = (1..modelCount).map { idx ->
            Model(modelId = "$name/model-$idx", chatSupported = true, contextLength = contextLength)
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

    private fun onboardingTask(
        provider: ProviderSetting.OpenAI,
        model: Model,
        credentialId: String,
        fingerprint: String,
    ) = ProbeTask(
        providerId = provider.id,
        credentialId = credentialId,
        modelId = model.id,
        expectedFingerprint = fingerprint,
        priority = ProbePriority.ONBOARDING,
    )

    @Test
    fun deferredBatchIsScheduledAndListenerSeesDeferThenCompletion() = runTest {
        var nowMs = 200_000_000L
        val provider = provider("deferredbatch", modelCount = 1)
        val model = provider.models.single()
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).authorizeProviderRouting(provider)
        val repo = InMemoryProbeRepo(settings)
        val calls = AtomicInteger(0)
        val limiter = InferenceActivityLimiter(now = { nowMs })
        val scheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ okStreamingFake(calls) }, now = { nowMs }),
            limiter = limiter,
            scope = backgroundScope,
            now = { nowMs },
        )
        val events = mutableListOf<Pair<ModelCheckStatus?, ProbeSkipReason?>>()
        val listener: ProbeItemFinishedListener = { _, check, skipReason ->
            events += check?.status to skipReason
        }
        scheduler.addItemFinishedListener(listener)
        val cred = provider.resolvedCredentials().single()
        scheduler.enqueue(
            onboardingTask(provider, model, cred.credentialId, modelCheckFingerprint(cred.provider, model)),
        )

        // Inference active: the scheduled drain defers instead of probing,
        // and the deferral is reported as deferred, never as completion.
        val lease = limiter.beginRealInference()
        scheduler.scheduleDrain()
        runCurrent()
        assertEquals(0, calls.get())
        assertEquals(1, scheduler.pendingCount())
        assertEquals(
            listOf(null to ProbeSkipReason.INFERENCE_ACTIVE_OR_QUIET),
            events,
        )

        // After inference + quiet window the same scheduled drain completes
        // the batch without any further caller draining by hand.
        limiter.endRealInference(lease)
        nowMs += POST_INFERENCE_QUIET_MS
        advanceTimeBy(POST_INFERENCE_QUIET_MS)
        runCurrent()
        assertEquals(1, calls.get())
        assertEquals(0, scheduler.pendingCount())
        assertEquals(ModelCheckStatus.OK to null, events.last())
        scheduler.removeItemFinishedListener(listener)
    }

    /** Chat passes; the tool stage 429s only on the "bad" credential. */
    private fun toolQuotaOnBadKeyFake(calls: AtomicInteger): Provider<ProviderSetting> =
        object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): TextGenerationResult {
                calls.incrementAndGet()
                val key = (providerSetting as? ProviderSetting.ApiKey)?.apiKey.orEmpty()
                if ("bad" in key) {
                    throw ProviderHttpException(statusCode = 429, retryAfterMs = 120_000L)
                }
                // No tool call: INVALID_REPLY tool status, but no auth/quota
                // failure, so this is a clean pass for onboarding purposes.
                return TextGenerationResult(
                    "r1",
                    params.model.modelId,
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Text("hi")),
                    ),
                )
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

    @Test
    fun toolStage429IsNotAnOnboardingPassAndDoesNotApproveModel() = runBlocking {
        val nowMs = 210_000_000L
        val badProvider = provider(
            "toolpassbad",
            modelCount = 1,
            apiKey = "sk-bad-secret",
            contextLength = 131_072,
        )
        val badModel = badProvider.models.single()
        val badSettings = Settings(
            providers = listOf(badProvider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).grantConsent(
            badProvider,
            badProvider.models,
            setOf(ConsentScope.PROBE, ConsentScope.CHAT, ConsentScope.PROGRAMMING),
        )
        val badRepo = InMemoryProbeRepo(badSettings)
        val calls = AtomicInteger(0)
        val badScheduler = ProbeScheduler(
            settingsRepo = badRepo,
            probe = ModelProbe({ toolQuotaOnBadKeyFake(calls) }, now = { nowMs }),
            limiter = InferenceActivityLimiter(now = { nowMs }),
            scope = testScope(),
            now = { nowMs },
        )
        val cred = badProvider.resolvedCredentials().single()
        badScheduler.enqueue(
            onboardingTask(
                badProvider,
                badModel,
                cred.credentialId,
                modelCheckFingerprint(cred.provider, badModel),
            ),
        )

        val report = badScheduler.drainOnce()
        assertEquals(1, report.executed)
        assertEquals(0, report.passed)
        // Chat eligibility stands in the recorded check...
        val check = badRepo.current.modelCheck(cred.provider, badModel)!!
        assertEquals(ModelCheckStatus.OK, check.status)
        assertEquals(ModelCheckStatus.QUOTA, check.toolStatus)
        // ...but the model is not approved for the free router.
        assertTrue(badRepo.current.freeRouter.approvedModelIds.isEmpty())
    }

    @Test
    fun onboardingContinuesToHealthySiblingCredentialAfterTool429() = runBlocking {
        val nowMs = 220_000_000L
        val provider = provider(
            "siblings",
            modelCount = 2,
            apiKey = "sk-bad-secret\nsk-good-secret",
            contextLength = 131_072,
        )
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).grantConsent(
            provider,
            provider.models,
            setOf(ConsentScope.PROBE, ConsentScope.CHAT, ConsentScope.PROGRAMMING),
        )
        val repo = InMemoryProbeRepo(settings)
        val calls = AtomicInteger(0)
        val scheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ toolQuotaOnBadKeyFake(calls) }, now = { nowMs }),
            limiter = InferenceActivityLimiter(now = { nowMs }),
            scope = testScope(),
            now = { nowMs },
        )
        val credentials = provider.resolvedCredentials()
        val badCred = credentials.single {
            ((it.provider as? ProviderSetting.ApiKey)?.apiKey.orEmpty()).contains("bad")
        }
        val goodCred = credentials.single {
            ((it.provider as? ProviderSetting.ApiKey)?.apiKey.orEmpty()).contains("good")
        }
        val first = provider.models[0]
        val second = provider.models[1]
        scheduler.enqueue(
            onboardingTask(provider, first, badCred.credentialId, modelCheckFingerprint(badCred.provider, first)),
        )
        scheduler.enqueue(
            onboardingTask(provider, first, goodCred.credentialId, modelCheckFingerprint(goodCred.provider, first)),
        )
        scheduler.enqueue(
            onboardingTask(provider, second, goodCred.credentialId, modelCheckFingerprint(goodCred.provider, second)),
        )

        val report = scheduler.drainOnce()
        // Bad key: chat+tool 429 (not a pass). Good key: clean pass and
        // approval. The third task is stopped by the onboarding call
        // budget (4 calls spent), NOT by the pass target: only one clean
        // pass was counted, so the target of 2 was never met.
        assertEquals(2, report.executed)
        assertEquals(1, report.passed)
        assertEquals(1, report.skippedByReason[ProbeSkipReason.BUDGET_EXHAUSTED])
        assertEquals(null, report.skippedByReason[ProbeSkipReason.ONBOARDING_TARGET_MET])
        assertEquals(listOf(first.id), repo.current.freeRouter.approvedModelIds)
    }

    @Test
    fun restrictedDrainNeverExecutesQueuedManualTaskDuringInference() = runBlocking {
        var nowMs = 230_000_000L
        val provider = provider("restricted", modelCount = 2)
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).authorizeProviderRouting(provider)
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
        val cred = provider.resolvedCredentials().single()
        val manual = ProbeTask(
            providerId = provider.id,
            credentialId = cred.credentialId,
            modelId = provider.models[0].id,
            expectedFingerprint = modelCheckFingerprint(cred.provider, provider.models[0]),
            priority = ProbePriority.MANUAL_EXPLICIT,
            force = true,
        )
        val onboarding = onboardingTask(
            provider,
            provider.models[1],
            cred.credentialId,
            modelCheckFingerprint(cred.provider, provider.models[1]),
        )
        scheduler.enqueue(manual)
        scheduler.enqueue(onboarding)

        // The RenManager tool's drain: only its own task, no waiting.
        val lease = limiter.beginRealInference()
        val report = scheduler.drainOnce(
            onlyTaskKeys = setOf(onboarding.key()),
            tryLockOnly = true,
        )
        // MANUAL bypasses quiet, but it is not the tool's task: untouched.
        assertEquals(0, calls.get())
        assertEquals(0, report.executed)
        assertEquals(1, report.deferredCount)
        assertEquals(2, scheduler.pendingCount())

        limiter.endRealInference(lease)
        nowMs += POST_INFERENCE_QUIET_MS
        val afterQuiet = scheduler.drainOnce()
        assertEquals(2, afterQuiet.executed)
        assertEquals(2, calls.get())
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun tryLockDrainReturnsDeferredInsteadOfWaitingForBusyDrain() = runBlocking {
        val nowMs = 240_000_000L
        val provider = provider("busydrain", modelCount = 2)
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).authorizeProviderRouting(provider)
        val repo = InMemoryProbeRepo(settings)
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val blockingFake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): TextGenerationResult = error("chat-only probe")

            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): Flow<StreamChunk> = flow {
                entered.complete(Unit)
                gate.await()
                emit(StreamChunk.TextDelta("t1", "OK"))
            }
        }
        val scheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ blockingFake }, now = { nowMs }),
            limiter = InferenceActivityLimiter(now = { nowMs }),
            scope = testScope(),
            now = { nowMs },
        )
        val cred = provider.resolvedCredentials().single()
        val first = onboardingTask(
            provider,
            provider.models[0],
            cred.credentialId,
            modelCheckFingerprint(cred.provider, provider.models[0]),
        )
        val second = onboardingTask(
            provider,
            provider.models[1],
            cred.credentialId,
            modelCheckFingerprint(cred.provider, provider.models[1]),
        )
        scheduler.enqueue(first)
        val busyDrain = async { scheduler.drainOnce() }
        entered.await()

        // Another drain holds the mutex: the tool's drain must not block
        // the turn, and its task counts as deferred, not zero.
        scheduler.enqueue(second)
        val report = scheduler.drainOnce(
            onlyTaskKeys = setOf(second.key()),
            tryLockOnly = true,
        )
        assertEquals(0, report.executed)
        assertEquals(1, report.deferredCount)

        gate.complete(Unit)
        assertEquals(2, busyDrain.await().executed)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun enqueueDedupReturnsAlreadyQueuedManualTask() = runBlocking {
        val nowMs = 250_000_000L
        val provider = provider("dedup", modelCount = 1)
        val model = provider.models.single()
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).authorizeProviderRouting(provider)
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
        val cred = provider.resolvedCredentials().single()
        val manual = ProbeTask(
            providerId = provider.id,
            credentialId = cred.credentialId,
            modelId = model.id,
            expectedFingerprint = modelCheckFingerprint(cred.provider, model),
            priority = ProbePriority.MANUAL_EXPLICIT,
            force = true,
        )
        scheduler.enqueue(manual)

        // The tool's ONBOARDING enqueue dedups into the MANUAL task; the
        // returned task tells the caller so it can count it as deferred
        // and exclude it from its restricted drain.
        val queued = scheduler.enqueue(
            onboardingTask(provider, model, cred.credentialId, modelCheckFingerprint(cred.provider, model)),
        )
        assertEquals(ProbePriority.MANUAL_EXPLICIT, queued.priority)
        assertEquals(1, scheduler.pendingCount())

        val lease = limiter.beginRealInference()
        val report = scheduler.drainOnce(onlyTaskKeys = emptySet(), tryLockOnly = true)
        assertEquals(0, report.executed)
        assertEquals(0, calls.get())
        assertEquals(1, scheduler.pendingCount())
        limiter.endRealInference(lease)
    }

    @Test
    fun chatGateExceptionIsCapturedAsInconclusiveNotPropagated() = runBlocking {
        val nowMs = 260_000_000L
        val provider = provider("gatechat", modelCount = 1, contextLength = 131_072)
        val model = provider.models.single()
        val calls = AtomicInteger(0)
        val probe = ModelProbe({ okStreamingFake(calls) }, now = { nowMs })

        val check = probe.check(
            provider.resolvedCredentials().single().provider,
            model,
            beforeCall = { throw IllegalStateException("settings write failed") },
        )
        assertEquals(ModelCheckStatus.INCONCLUSIVE, check.status)
        assertEquals(0, calls.get())
    }

    @Test
    fun toolGateExceptionKeepsChatResultAndSkipsToolStage() = runBlocking {
        val nowMs = 270_000_000L
        val provider = provider("gatetool", modelCount = 1, contextLength = 131_072)
        val model = provider.models.single()
        val calls = AtomicInteger(0)
        val probe = ModelProbe({ okStreamingFake(calls) }, now = { nowMs })

        val check = probe.check(
            provider.resolvedCredentials().single().provider,
            model,
            includeToolProbe = true,
            beforeCall = { stage ->
                if (stage == ProbeCallStage.CHAT) {
                    true
                } else {
                    throw IllegalStateException("settings write failed")
                }
            },
        )
        assertEquals(ModelCheckStatus.OK, check.status)
        assertEquals(null, check.toolStatus)
        assertEquals(1, calls.get())
    }

    /** Repository whose update/read can be made to throw on cue. */
    private class FailingProbeRepo(
        initial: Settings,
        var updateFailuresRemaining: Int = 0,
        var failOnReadNumber: Int = -1,
    ) : ProbeSettingsRepository {
        @Volatile
        var current: Settings = initial
            private set
        private var reads = 0

        override suspend fun read(): Settings {
            reads++
            if (reads == failOnReadNumber) throw IllegalStateException("read failed")
            return current
        }

        override suspend fun update(transform: (Settings) -> Settings) {
            if (updateFailuresRemaining > 0) {
                updateFailuresRemaining--
                throw IllegalStateException("update failed")
            }
            current = transform(current)
        }
    }

    @Test
    fun gateExceptionSkipsTaskAndDeferredTaskSurvivesRound() = runBlocking {
        var nowMs = 280_000_000L
        val provider = provider("gateround", modelCount = 2)
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).authorizeProviderRouting(provider)
        val repo = FailingProbeRepo(settings, updateFailuresRemaining = 1)
        val calls = AtomicInteger(0)
        val limiter = InferenceActivityLimiter(now = { nowMs })
        val scheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ okStreamingFake(calls) }, now = { nowMs }),
            limiter = limiter,
            scope = testScope(),
            now = { nowMs },
        )
        val cred = provider.resolvedCredentials().single()
        // MANUAL runs first during inference and its gate write throws;
        // ONBOARDING defers. Neither the exception nor the deferral may
        // lose the deferred task.
        scheduler.enqueue(
            ProbeTask(
                providerId = provider.id,
                credentialId = cred.credentialId,
                modelId = provider.models[0].id,
                expectedFingerprint = modelCheckFingerprint(cred.provider, provider.models[0]),
                priority = ProbePriority.MANUAL_EXPLICIT,
                force = true,
            ),
        )
        scheduler.enqueue(
            onboardingTask(
                provider,
                provider.models[1],
                cred.credentialId,
                modelCheckFingerprint(cred.provider, provider.models[1]),
            ),
        )
        val lease = limiter.beginRealInference()
        val report = scheduler.drainOnce()
        assertEquals(0, report.executed)
        assertEquals(1, report.skippedByReason[ProbeSkipReason.NOT_PROBEABLE])
        assertEquals(1, report.deferredCount)
        assertEquals(1, scheduler.pendingCount())
        assertEquals(0, calls.get())

        limiter.endRealInference(lease)
        nowMs += POST_INFERENCE_QUIET_MS
        val afterQuiet = scheduler.drainOnce()
        assertEquals(1, afterQuiet.executed)
        assertEquals(1, calls.get())
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun deferredTasksAreRequeuedEvenWhenDrainThrows() = runBlocking {
        val nowMs = 290_000_000L
        val provider = provider("drainthrows", modelCount = 2)
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).authorizeProviderRouting(provider)
        // First task defers (inference active); reading settings for the
        // second task throws mid-round.
        val repo = FailingProbeRepo(settings, failOnReadNumber = 2)
        val calls = AtomicInteger(0)
        val limiter = InferenceActivityLimiter(now = { nowMs })
        val scheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ okStreamingFake(calls) }, now = { nowMs }),
            limiter = limiter,
            scope = testScope(),
            now = { nowMs },
        )
        val cred = provider.resolvedCredentials().single()
        scheduler.enqueue(
            onboardingTask(
                provider,
                provider.models[0],
                cred.credentialId,
                modelCheckFingerprint(cred.provider, provider.models[0]),
            ),
        )
        scheduler.enqueue(
            ProbeTask(
                providerId = provider.id,
                credentialId = cred.credentialId,
                modelId = provider.models[1].id,
                expectedFingerprint = modelCheckFingerprint(cred.provider, provider.models[1]),
                priority = ProbePriority.STEADY_STATE,
            ),
        )
        val lease = limiter.beginRealInference()
        val outcome = runCatching { scheduler.drainOnce() }
        limiter.endRealInference(lease)
        assertTrue(outcome.isFailure)
        // The deferred ONBOARDING task is back in the queue, not dropped.
        assertEquals(1, scheduler.pendingCount())
        assertEquals(0, calls.get())
    }

    @Test
    fun chatOnlyRecheckPreservesCoherentToolEvidence() {
        val nowMs = 300_000_000L
        val provider = provider("coherent", modelCount = 1, contextLength = 131_072)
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
        // Agent evidence never floats without its BASIC stage.
        assertEquals(ModelCheckStatus.OK, recorded.toolStatus)
        assertEquals(ModelCheckStatus.OK, recorded.agentToolStatus)
        assertEquals(ToolCapabilityLevel.AGENT, recorded.toolLevel)
        assertEquals(null, recorded.toolAuthOrQuotaFailure())
    }

    @Test
    fun chatOnlyRecheckDropsStaleAgentAuthFailure() {
        val nowMs = 310_000_000L
        val provider = provider("staleagent", modelCount = 1, contextLength = 131_072)
        val model = provider.models.single()
        val cred = provider.resolvedCredentials().single()
        val basicCheck = ModelCheck(
            providerId = provider.id,
            modelId = model.id,
            fingerprint = modelCheckFingerprint(cred.provider, model),
            checkedAt = nowMs,
            durationMs = 100L,
            status = ModelCheckStatus.OK,
            toolsVerified = true,
            toolStatus = ModelCheckStatus.OK,
            credentialId = cred.credentialId,
            toolLevel = ToolCapabilityLevel.BASIC,
            toolVerifiedAt = nowMs,
            agentToolStatus = ModelCheckStatus.AUTH_ERROR,
            agentToolHttpStatus = 401,
            agentRetryAfterMs = 60_000L,
        )
        val chatOnlyRecheck = basicCheck.copy(
            checkedAt = nowMs + 60_000L,
            toolsVerified = false,
            toolStatus = null,
            toolLevel = ToolCapabilityLevel.NONE,
            toolVerifiedAt = 0L,
            agentToolStatus = null,
            agentToolHttpStatus = null,
            agentRetryAfterMs = null,
        )
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(automaticManagement = true),
        ).recordModelCheck(basicCheck).recordModelCheck(chatOnlyRecheck)

        val recorded = settings.modelCheck(cred.provider, model)!!
        assertEquals(ModelCheckStatus.OK, recorded.status)
        assertEquals(ModelCheckStatus.OK, recorded.toolStatus)
        assertEquals(ToolCapabilityLevel.BASIC, recorded.toolLevel)
        // The stale agent 401 does not brand the fresh record.
        assertEquals(null, recorded.agentToolStatus)
        assertEquals(null, recorded.agentToolHttpStatus)
        assertEquals(null, recorded.agentRetryAfterMs)
        assertEquals(null, recorded.toolAuthOrQuotaFailure())
    }
}
