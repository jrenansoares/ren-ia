package br.com.projetoia.app.data.ai.opencode

import br.com.projetoia.app.data.ai.ConsentScope
import br.com.projetoia.app.data.ai.withProviderTrust
import br.com.projetoia.app.data.ai.hasChatTrust
import br.com.projetoia.app.data.ai.hasProgrammingTrust
import br.com.projetoia.app.data.ai.ModelCheck
import br.com.projetoia.app.data.ai.ModelCheckStatus
import br.com.projetoia.app.data.ai.ModelSelectionMode
import br.com.projetoia.app.data.ai.ProgrammingRankingRequest
import br.com.projetoia.app.data.ai.RouteConsent
import br.com.projetoia.app.data.ai.RouteBlockReason
import br.com.projetoia.app.data.ai.ToolCapabilityLevel
import br.com.projetoia.app.data.ai.modelCheckFingerprint
import br.com.projetoia.app.data.ai.rankProgrammingRoutes
import br.com.projetoia.app.data.ai.recordModelCheck
import br.com.projetoia.app.data.ai.resolvedCredentials
import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelPricing
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Audit corrections (Fases 1-3), Tarefa 3: Alto 4 (OpenCode deadline and
 * unknown output) plus the Programming/OpenCode mediums.
 */
class AuditCorrectionsProgrammingTest {
    private val now = 1_800_600_000_000L

    private fun buildSettings(
        providers: List<ProviderSetting>,
        selectionMode: ModelSelectionMode = ModelSelectionMode.AUTO,
        scopes: Set<ConsentScope> = setOf(ConsentScope.PROBE, ConsentScope.CHAT, ConsentScope.PROGRAMMING),
    ): Settings {
        var s = Settings(
            providers = providers,
            freeRouter = FreeRouterSettings(
                enabled = true,
                selectionMode = selectionMode,
            ),
        )
        providers.forEach { p ->
            s = s.withProviderTrust(
                p,
                chat = ConsentScope.CHAT in scopes || ConsentScope.PROBE in scopes,
                programming = ConsentScope.PROGRAMMING in scopes,
            )
            p.resolvedCredentials().forEach { cred ->
                p.models.forEach { m ->
                    s = s.recordModelCheck(
                        ModelCheck(
                            providerId = p.id,
                            modelId = m.id,
                            fingerprint = modelCheckFingerprint(cred.provider, m),
                            checkedAt = now,
                            durationMs = 100L,
                            status = ModelCheckStatus.OK,
                            toolsVerified = true,
                            credentialId = cred.credentialId,
                            toolLevel = ToolCapabilityLevel.AGENT,
                            toolVerifiedAt = now,
                            agentToolStatus = ModelCheckStatus.OK,
                        ),
                    )
                }
            }
        }
        return s
    }

    private fun provider(name: String, model: Model): ProviderSetting.OpenAI =
        ProviderSetting.OpenAI(
            name = name,
            baseUrl = "https://${name.lowercase()}.test/v1",
            apiKey = "sk-$name",
            models = listOf(model),
        )

    private fun textProvider(
        onGenerate: suspend (ProviderSetting, TextGenerationParams) -> TextGenerationResult,
    ): (ProviderSetting) -> Provider<ProviderSetting> = { setting ->
        object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ) = error("unused")

            override suspend fun generateText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ): TextGenerationResult = onGenerate(setting, params)
        }
    }

    private fun okResult(params: TextGenerationParams, text: String = "ok"): TextGenerationResult =
        TextGenerationResult(
            "id",
            params.model.modelId,
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text))),
        )

    // Alto 4: the shared step budget caps every attempt, so 3 attempts can
    // never stack past the gateway timeout.
    @Test
    fun attemptBudgetIsBoundedByRemainingStepBudget() {
        assertEquals(120_000L, OPENCODE_STEP_FAILOVER_DEADLINE_MS)
        assertTrue(OPENCODE_STEP_DEADLINE_MS < OpenCodeConfig.REQUEST_TIMEOUT_MS)
        // First attempt: full per-attempt cap.
        assertEquals(120_000L, openCodeAttemptBudgetMs(OPENCODE_STEP_DEADLINE_MS, OPENCODE_STEP_FAILOVER_DEADLINE_MS))
        // After two full attempts only the step remainder is left, never another 120s.
        val afterTwo = OPENCODE_STEP_DEADLINE_MS - 2 * OPENCODE_STEP_FAILOVER_DEADLINE_MS
        assertEquals(afterTwo, openCodeAttemptBudgetMs(afterTwo, OPENCODE_STEP_FAILOVER_DEADLINE_MS))
        assertTrue(2 * OPENCODE_STEP_FAILOVER_DEADLINE_MS + afterTwo <= OpenCodeConfig.REQUEST_TIMEOUT_MS)
        // Exhausted budget starts no new attempt.
        assertEquals(0L, openCodeAttemptBudgetMs(0L, OPENCODE_STEP_FAILOVER_DEADLINE_MS))
        assertEquals(0L, openCodeAttemptBudgetMs(-5_000L, OPENCODE_STEP_FAILOVER_DEADLINE_MS))
    }

    // Alto 4: a hung attempt is cut by the deadline and fails over inside the
    // same step instead of burning the whole gateway timeout.
    @Test
    fun hungAttemptTimesOutAndFailsOverWithinStepBudget() = runBlocking {
        val mPrimary = Model(modelId = "anthropic/claude-sonnet-4", displayName = "Primary", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val mFallback = Model(modelId = "qwen/qwen3-coder", displayName = "Fallback", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val p1 = provider("P1", mPrimary)
        val p2 = provider("P2", mFallback)
        val settings = buildSettings(listOf(p1, p2))
        val called = mutableListOf<Uuid>()
        val router = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = textProvider { setting, params ->
                called += params.model.id
                if (setting.id == p1.id) delay(60_000L) // hung leader
                okResult(params, "recovered")
            },
            status = MutableStateFlow(null),
            task = "step",
            selectedModelId = null,
            conversationId = Uuid.random(),
            now = { now + 1_000L },
            attemptDeadlineMs = 150L,
            stepDeadlineMs = 5_000L,
        )
        router.initializeSession()
        val started = System.nanoTime()
        val result = router.completeStep(
            OpenAiBridgeRequest(mPrimary.id.toString(), listOf(UIMessage.user("go")), emptyList(), 2_048, false),
        )
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertEquals("recovered", result.message.toText())
        assertEquals(listOf(mPrimary.id, mFallback.id), called)
        assertTrue("hung attempt must be cut near the deadline, took ${elapsedMs}ms", elapsedMs < 4_000L)
        assertEquals(mFallback.id, router.activeRoute!!.model.id)
    }

    // Alto 4: when the step budget is exhausted no further attempt starts,
    // even if candidates remain.
    @Test
    fun exhaustedStepBudgetStartsNoFurtherAttempt() = runBlocking {
        val m1 = Model(modelId = "anthropic/claude-sonnet-4", displayName = "Primary", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val m2 = Model(modelId = "qwen/qwen3-coder", displayName = "Fallback", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val m3 = Model(modelId = "deepseek/deepseek-v3", displayName = "Third", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val p1 = provider("P1", m1)
        val p2 = provider("P2", m2)
        val p3 = provider("P3", m3)
        val settings = buildSettings(listOf(p1, p2, p3))
        val called = mutableListOf<Uuid>()
        val router = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = textProvider { _, params ->
                called += params.model.id
                delay(60_000L)
                okResult(params)
            },
            status = MutableStateFlow(null),
            task = "step",
            selectedModelId = null,
            conversationId = Uuid.random(),
            now = { now + 1_000L },
            attemptDeadlineMs = 120L,
            stepDeadlineMs = 180L,
        )
        router.initializeSession()
        try {
            router.completeStep(
                OpenAiBridgeRequest(m1.id.toString(), listOf(UIMessage.user("go")), emptyList(), 2_048, false),
            )
            fail("all attempts hang: the step must fail inside its budget")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("Nenhuma IA gratuita"))
        }
        // 120ms first attempt + at most the ~60ms remainder: never a third attempt.
        assertTrue("expected at most 2 attempts inside a 180ms step budget, got $called", called.size <= 2)
    }

    // Alto 4: unknown maxOutputTokens never enters Programming ranking.
    @Test
    fun unknownMaxOutputTokensIsBlockedFromProgrammingRanking() {
        val mKnown = Model(modelId = "qwen/qwen3-coder", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val mUnknownOut = Model(modelId = "anthropic/claude-sonnet-4", chatSupported = true, contextLength = 131_072, maxOutputTokens = null)
        val settings = buildSettings(listOf(provider("P1", mKnown), provider("P2", mUnknownOut)))
        val decision = settings.rankProgrammingRoutes(ProgrammingRankingRequest(now = now + 1_000L))
        assertEquals(listOf(mKnown.id), decision.routes.map { it.model.id })
        assertEquals(
            RouteBlockReason.UNKNOWN_OUTPUT_TOKENS,
            decision.blocked.first { it.model.id == mUnknownOut.id }.reason,
        )
    }

    // Modelos v2: the Programming-trust confirmation itself carries the
    // cost terms, so programming trust alone admits an unknown-cost route;
    // chat trust alone never sends code, and no trust blocks.
    @Test
    fun unknownCostRequiresExplicitCostAuthorization() {
        val m = Model(modelId = "qwen/qwen3-coder", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val p = provider("P1", m)
        val noTrust = buildSettings(listOf(p), scopes = emptySet())
        val blockedDecision = noTrust.rankProgrammingRoutes(ProgrammingRankingRequest(now = now + 1_000L))
        assertTrue(blockedDecision.routes.isEmpty())
        assertEquals(
            RouteBlockReason.MISSING_CONSENT,
            blockedDecision.blocked.single().reason,
        )
        val chatOnly = buildSettings(listOf(p), scopes = setOf(ConsentScope.CHAT))
        assertTrue(
            chatOnly.rankProgrammingRoutes(ProgrammingRankingRequest(now = now + 1_000L)).routes.isEmpty(),
        )
        val programmingOnly = buildSettings(listOf(p), scopes = setOf(ConsentScope.PROGRAMMING))
        assertEquals(
            listOf(m.id),
            programmingOnly.rankProgrammingRoutes(ProgrammingRankingRequest(now = now + 1_000L)).routes.map { it.model.id },
        )
    }

    // Medium: positive or unreadable price keeps blocking even with every consent.
    @Test
    fun positiveOrUnreadablePriceStaysBlockedInProgramming() {
        val mPaid = Model(
            modelId = "qwen/qwen3-coder", chatSupported = true, contextLength = 131_072,
            maxOutputTokens = 8_192, pricing = ModelPricing(prompt = "0.001", completion = "0.002"),
        )
        val mUnreadable = Model(
            modelId = "anthropic/claude-sonnet-4", chatSupported = true, contextLength = 131_072,
            maxOutputTokens = 8_192, pricing = ModelPricing(prompt = "free?", completion = "0"),
        )
        val settings = buildSettings(listOf(provider("P1", mPaid), provider("P2", mUnreadable)))
        val decision = settings.rankProgrammingRoutes(ProgrammingRankingRequest(now = now + 1_000L))
        assertTrue(decision.routes.isEmpty())
        assertTrue(decision.blocked.all { it.reason == RouteBlockReason.PAID_OR_UNREADABLE_PRICE })
    }

    // Medium: the quality floor 60 binds PINNED exactly like automatic
    // selection, in native Programming and OpenCode alike.
    @Test
    fun pinnedBelowFloorModelIsBlockedLikeAutomatic() {
        val mWeak = Model(modelId = "meta-llama/llama-3.1-8b-instant", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val mStrong = Model(modelId = "qwen/qwen3-coder", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val settings = buildSettings(
            listOf(provider("P1", mWeak), provider("P2", mStrong)),
            selectionMode = ModelSelectionMode.PINNED,
        )
        val pinnedWeak = settings.rankProgrammingRoutes(
            ProgrammingRankingRequest(
                preferredModelId = mWeak.id,
                selectionMode = ModelSelectionMode.PINNED,
                now = now + 1_000L,
            ),
        )
        assertTrue(pinnedWeak.routes.isEmpty())
        assertEquals(
            RouteBlockReason.BELOW_CODE_QUALITY_FLOOR,
            pinnedWeak.blocked.first { it.model.id == mWeak.id }.reason,
        )
        // PINNED with no selection never degrades into automatic choice.
        val pinnedNone = settings.rankProgrammingRoutes(
            ProgrammingRankingRequest(selectionMode = ModelSelectionMode.PINNED, now = now + 1_000L),
        )
        assertTrue(pinnedNone.routes.isEmpty())
    }

    // Medium: small_model is guaranteed distinct from the primary when another
    // eligible model exists, and the OpenCode config exposes only
    // primary + small_model (fallbacks stay inside the router).
    @Test
    fun smallModelIsDistinctAndConfigExposesOnlyPrimaryAndSmall() = runBlocking {
        val mPrimary = Model(modelId = "anthropic/claude-sonnet-4", displayName = "Primary", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val mSecond = Model(modelId = "qwen/qwen3-coder", displayName = "Second", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val mThird = Model(modelId = "deepseek/deepseek-v3", displayName = "Third", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val settings = buildSettings(listOf(provider("P1", mPrimary), provider("P2", mSecond), provider("P3", mThird)))
        val decision = settings.rankProgrammingRoutes(ProgrammingRankingRequest(now = now + 1_000L))
        assertEquals(mPrimary.id, decision.primary!!.route.model.id)
        assertTrue(decision.smallModel!!.route.model.id != mPrimary.id)

        val router = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = textProvider { _, params -> okResult(params) },
            status = MutableStateFlow(null),
            task = "step",
            selectedModelId = null,
            conversationId = Uuid.random(),
            now = { now + 1_000L },
        )
        val plan = router.initializeSession()
        assertTrue(plan.fallbacks.isNotEmpty())
        assertEquals(
            setOf(plan.primary.model.id.toString(), plan.smallModel.model.id.toString()),
            plan.openCodeModels.map { it.id }.toSet(),
        )
        val config = OpenCodeConfig.content("http://127.0.0.1:49998/v1", plan.openCodeModels, plan.smallModelId)
        plan.fallbacks
            .filter { it.model.id != plan.smallModel.model.id }
            .forEach { fallback ->
                assertTrue(
                    "fallback ${fallback.model.id} must not be exposed to OpenCode",
                    !config.contains(fallback.model.id.toString()),
                )
            }
    }

    private fun readTool(): Tool = Tool(
        name = "read",
        description = "Read a file inside the project",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    putJsonObject("path") { put("type", "string") }
                },
                required = listOf("path"),
            )
        },
        execute = { error("never executed in gateway") },
    )

    // Bloqueio 2 (doom loop imediato): semantic duplication (same tool +
    // arguments, fresh id) of the immediately previous executed step, with
    // no progress since, is detected and never returned for re-execution.
    @Test
    fun semanticDuplicateStepIsRejectedAndFailsOver() = runBlocking {
        val m1 = Model(modelId = "anthropic/claude-sonnet-4", displayName = "Primary", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val m2 = Model(modelId = "qwen/qwen3-coder", displayName = "Fallback", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val p1 = provider("P1", m1)
        val p2 = provider("P2", m2)
        val settings = buildSettings(listOf(p1, p2))
        val router = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = textProvider { setting, params ->
                if (setting.id == p1.id) {
                    // Same tool + same args as the executed step, new id, reordered JSON keys.
                    TextGenerationResult(
                        "dup",
                        params.model.modelId,
                        UIMessage(
                            role = MessageRole.ASSISTANT,
                            parts = listOf(UIMessagePart.Tool("call-NEW", "read", """{ "path" : "README.md" }""")),
                        ),
                    )
                } else {
                    okResult(params, "next step")
                }
            },
            status = MutableStateFlow(null),
            task = "step",
            selectedModelId = null,
            conversationId = Uuid.random(),
            now = { now + 1_000L },
        )
        router.initializeSession()
        val history = listOf(
            UIMessage.user("inspect"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call-1",
                        toolName = "read",
                        input = """{"path":"README.md"}""",
                        output = listOf(UIMessagePart.Text("contents")),
                    ),
                ),
            ),
        )
        val result = router.completeStep(
            OpenAiBridgeRequest(m1.id.toString(), history, listOf(readTool()), 2_048, false),
        )
        assertEquals("next step", result.message.toText())
        assertTrue(result.message.getTools().isEmpty())
        assertEquals(m2.id, router.activeRoute!!.model.id)
    }

    // Medium: a route that failed in the session is not retried as the anchor
    // of the next step; candidates are re-ranked after the failure.
    @Test
    fun failedRouteIsNotRetriedAsAnchorOfNextStep() = runBlocking {
        val m1 = Model(modelId = "anthropic/claude-sonnet-4", displayName = "Primary", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val m2 = Model(modelId = "qwen/qwen3-coder", displayName = "Fallback", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val p1 = provider("P1", m1)
        val p2 = provider("P2", m2)
        val settings = buildSettings(listOf(p1, p2))
        var p1Healthy = false
        val called = mutableListOf<Uuid>()
        val router = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = textProvider { setting, params ->
                called += params.model.id
                if (setting.id == p1.id && !p1Healthy) throw java.io.IOException("down")
                okResult(params)
            },
            status = MutableStateFlow(null),
            task = "step",
            selectedModelId = null,
            conversationId = Uuid.random(),
            now = { now + 1_000L },
        )
        router.initializeSession()
        router.completeStep(OpenAiBridgeRequest(m1.id.toString(), listOf(UIMessage.user("one")), emptyList(), 2_048, false))
        assertEquals(listOf(m1.id, m2.id), called)
        // Even if P1 recovers, the anchor does not jump back to the route
        // that failed; the step stays on the re-ranked survivor (P1 may
        // return to the fallback pool, never as the anchor).
        p1Healthy = true
        called.clear()
        router.completeStep(OpenAiBridgeRequest(m1.id.toString(), listOf(UIMessage.user("two")), emptyList(), 2_048, false))
        assertEquals(listOf(m2.id), called)
    }

    // Medium: parallel gateway requests are serialized inside the session, so
    // emitted/executed state is never read or written concurrently.
    @Test
    fun parallelGatewayStepsAreSerialized() = runBlocking {
        val m1 = Model(modelId = "anthropic/claude-sonnet-4", displayName = "Primary", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val p1 = provider("P1", m1)
        val settings = buildSettings(listOf(p1))
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val router = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = textProvider { _, params ->
                val current = inFlight.incrementAndGet()
                maxInFlight.updateAndGet { maxOf(it, current) }
                delay(80L)
                inFlight.decrementAndGet()
                okResult(params)
            },
            status = MutableStateFlow(null),
            task = "step",
            selectedModelId = null,
            conversationId = Uuid.random(),
            now = { now + 1_000L },
        )
        router.initializeSession()
        coroutineScope {
            val a = async {
                router.completeStep(OpenAiBridgeRequest(m1.id.toString(), listOf(UIMessage.user("a")), emptyList(), 2_048, false))
            }
            val b = async {
                router.completeStep(OpenAiBridgeRequest(m1.id.toString(), listOf(UIMessage.user("b")), emptyList(), 2_048, false))
            }
            a.await()
            b.await()
        }
        assertEquals(1, maxInFlight.get())
        assertEquals(2, router.stepTelemetry.count { it.succeeded })
    }

    // Modelos v2: trust is per provider, so a swapped/future catalog
    // model keeps trust; Programming still needs its own technical
    // gates (validated tools for that model), which the swap lacks.
    @Test
    fun swappingTextualModelIdKeepsProviderTrustButNotProgrammingGates() {
        val m = Model(modelId = "qwen/qwen3-coder", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val p = provider("P1", m)
        val settings = buildSettings(listOf(p))
        assertTrue(settings.hasProgrammingTrust(p))
        assertTrue(settings.hasChatTrust(p))
        val swapped = m.copy(modelId = "vendor/other-model")
        assertEquals(m.id, swapped.id)
        val swappedProvider = p.copy(models = listOf(swapped))
        assertTrue(settings.hasProgrammingTrust(swappedProvider))
        assertTrue(settings.hasChatTrust(swappedProvider))
        val decision = settings.copy(providers = listOf(swappedProvider))
            .rankProgrammingRoutes(ProgrammingRankingRequest(now = now + 1_000L))
        assertTrue(decision.routes.isEmpty())
    }

    // Bloqueio 1: the step clock starts at entry, before the mutex. A
    // parallel request queued behind a long step has its budget consumed by
    // the queue and never calls a provider with a fresh budget.
    @Test
    fun queuedParallelStepBudgetIsConsumedByQueue() = runBlocking {
        val m1 = Model(modelId = "anthropic/claude-sonnet-4", displayName = "Primary", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val settings = buildSettings(listOf(provider("P1", m1)))
        val fakeNanos = AtomicLong(0L)
        val calls = AtomicInteger(0)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val router = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = textProvider { _, params ->
                if (calls.incrementAndGet() == 1) {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                    // The first step burns 6s of the (fake) clock, past the
                    // queued step's whole 5s budget.
                    fakeNanos.addAndGet(6_000_000_000L)
                }
                okResult(params)
            },
            status = MutableStateFlow(null),
            task = "step",
            selectedModelId = null,
            conversationId = Uuid.random(),
            now = { now + 1_000L },
            clockNanos = { fakeNanos.get() },
            attemptDeadlineMs = 5_000L,
            stepDeadlineMs = 5_000L,
        )
        router.initializeSession()
        coroutineScope {
            val first = async {
                router.completeStep(OpenAiBridgeRequest(m1.id.toString(), listOf(UIMessage.user("a")), emptyList(), 2_048, false))
            }
            firstStarted.await()
            val second = async {
                runCatching {
                    router.completeStep(OpenAiBridgeRequest(m1.id.toString(), listOf(UIMessage.user("b")), emptyList(), 2_048, false))
                }
            }
            delay(100L) // let the second request enter and queue on the mutex
            releaseFirst.complete(Unit)
            first.await()
            val queued = second.await()
            assertTrue(queued.isFailure)
            assertTrue(queued.exceptionOrNull() is IllegalStateException)
        }
        assertEquals("queued step must not spend quota after its budget", 1, calls.get())
    }

    // Baixo: pinned mode has no failover, so its single attempt may use the
    // whole step budget; the 120s failover cap must not kill it, and a real
    // overrun still surfaces as a visible pinned failure with one call.
    @Test
    fun pinnedAttemptUsesWholeStepBudgetNotFailoverCap() = runBlocking {
        val m1 = Model(modelId = "anthropic/claude-sonnet-4", displayName = "Pinned", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val settings = buildSettings(listOf(provider("P1", m1)), selectionMode = ModelSelectionMode.PINNED)
        val slowRouter = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = textProvider { _, params ->
                delay(300L) // past the 100ms failover cap, inside the step budget
                okResult(params, "long generation")
            },
            status = MutableStateFlow(null),
            task = "step",
            selectedModelId = m1.id,
            conversationId = Uuid.random(),
            now = { now + 1_000L },
            attemptDeadlineMs = 100L,
            stepDeadlineMs = 5_000L,
        )
        slowRouter.initializeSession()
        val result = slowRouter.completeStep(
            OpenAiBridgeRequest(m1.id.toString(), listOf(UIMessage.user("go")), emptyList(), 2_048, false),
        )
        assertEquals("long generation", result.message.toText())

        val calls = AtomicInteger(0)
        val hungRouter = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = textProvider { _, params ->
                calls.incrementAndGet()
                delay(60_000L)
                okResult(params)
            },
            status = MutableStateFlow(null),
            task = "step",
            selectedModelId = m1.id,
            conversationId = Uuid.random(),
            now = { now + 1_000L },
            attemptDeadlineMs = 100L,
            stepDeadlineMs = 250L,
        )
        hungRouter.initializeSession()
        val started = System.nanoTime()
        try {
            hungRouter.completeStep(
                OpenAiBridgeRequest(m1.id.toString(), listOf(UIMessage.user("go")), emptyList(), 2_048, false),
            )
            fail("hung pinned attempt must fail at the step deadline")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("Modelo fixado excedeu"))
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue("pinned budget is the step budget, not the cap: ${elapsedMs}ms", elapsedMs >= 200L)
        assertEquals(1, calls.get())
    }

    // Bloqueio 2: re-reading the same file after another executed step
    // (read -> edit -> read again) is legitimate, not duplication.
    @Test
    fun rereadAfterInterveningExecutedStepIsAllowed() = runBlocking {
        val m1 = Model(modelId = "anthropic/claude-sonnet-4", displayName = "Primary", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val settings = buildSettings(listOf(provider("P1", m1)))
        val router = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = textProvider { _, params ->
                TextGenerationResult(
                    "again",
                    params.model.modelId,
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(UIMessagePart.Tool("call-3", "read", """{"path":"README.md"}""")),
                    ),
                )
            },
            status = MutableStateFlow(null),
            task = "step",
            selectedModelId = null,
            conversationId = Uuid.random(),
            now = { now + 1_000L },
        )
        router.initializeSession()
        fun executed(id: String, tool: String, input: String) = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = id,
                    toolName = tool,
                    input = input,
                    output = listOf(UIMessagePart.Text("done")),
                ),
            ),
        )
        val history = listOf(
            UIMessage.user("inspect and fix"),
            executed("call-1", "read", """{"path":"README.md"}"""),
            executed("call-2", "edit", """{"path":"README.md","patch":"x"}"""),
        )
        val editTool = Tool(
            name = "edit",
            description = "Edit a file inside the project",
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        putJsonObject("path") { put("type", "string") }
                    },
                    required = listOf("path"),
                )
            },
            execute = { error("never executed in gateway") },
        )
        val result = router.completeStep(
            OpenAiBridgeRequest(m1.id.toString(), history, listOf(readTool(), editTool), 2_048, false),
        )
        assertEquals(listOf("read"), result.message.getTools().map { it.toolName })
        assertEquals(m1.id, router.activeRoute!!.model.id)
    }

    // Bloqueio 2: a scoped doom-loop repeat fails over inside the step but
    // does not ban the route; it can serve a later step again.
    @Test
    fun doomLoopRepeatDoesNotBanRoute() = runBlocking {
        val m1 = Model(modelId = "anthropic/claude-sonnet-4", displayName = "Primary", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val m2 = Model(modelId = "qwen/qwen3-coder", displayName = "Fallback", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val p1 = provider("P1", m1)
        val p2 = provider("P2", m2)
        val settings = buildSettings(listOf(p1, p2))
        var step = 0
        val router = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = textProvider { setting, params ->
                when {
                    step == 0 && setting.id == p1.id -> TextGenerationResult(
                        "dup",
                        params.model.modelId,
                        UIMessage(
                            role = MessageRole.ASSISTANT,
                            parts = listOf(UIMessagePart.Tool("call-NEW", "read", """{"path":"README.md"}""")),
                        ),
                    )
                    step == 0 -> okResult(params, "fallback step")
                    setting.id == p2.id -> throw java.io.IOException("fallback down")
                    else -> okResult(params, "primary back")
                }
            },
            status = MutableStateFlow(null),
            task = "step",
            selectedModelId = null,
            conversationId = Uuid.random(),
            now = { now + 1_000L },
        )
        router.initializeSession()
        val history = listOf(
            UIMessage.user("inspect"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call-1",
                        toolName = "read",
                        input = """{"path":"README.md"}""",
                        output = listOf(UIMessagePart.Text("contents")),
                    ),
                ),
            ),
        )
        val first = router.completeStep(
            OpenAiBridgeRequest(m1.id.toString(), history, listOf(readTool()), 2_048, false),
        )
        assertEquals("fallback step", first.message.toText())
        step = 1
        val second = router.completeStep(
            OpenAiBridgeRequest(m1.id.toString(), listOf(UIMessage.user("next")), emptyList(), 2_048, false),
        )
        assertEquals("primary back", second.message.toText())
    }

    // Médio: equivalent number spellings share one signature; keys are
    // escaped so distinct keys never collide; strings differ from numbers.
    @Test
    fun equivalentNumbersShareToolCallSignature() {
        assertEquals(
            toolCallSignature("read", """{"offset":1,"limit":100}"""),
            toolCallSignature("read", """{"limit":1e2,"offset":1.0}"""),
        )
        assertEquals(
            toolCallSignature("read", """{"offset":0}"""),
            toolCallSignature("read", """{"offset":0.00}"""),
        )
        assertTrue(
            toolCallSignature("read", """{"offset":"1"}""") !=
                toolCallSignature("read", """{"offset":1}"""),
        )
        assertTrue(
            toolCallSignature("read", """{"a
b":1}""") !=
                toolCallSignature("read", """{"a\nb":1}"""),
        )
        assertTrue(
            toolCallSignature("read", """{"a"b":1}""") !=
                toolCallSignature("read", """{"a":1,"b":1}"""),
        )
    }

    // Baixo: a transient failure is not a permanent ban. After another
    // route succeeds, the failed route returns to the pool and can serve
    // again when the survivor later fails.
    @Test
    fun transientlyFailedRouteReturnsAfterLaterSuccess() = runBlocking {
        val m1 = Model(modelId = "anthropic/claude-sonnet-4", displayName = "Primary", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val m2 = Model(modelId = "qwen/qwen3-coder", displayName = "Fallback", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val p1 = provider("P1", m1)
        val p2 = provider("P2", m2)
        val settings = buildSettings(listOf(p1, p2))
        var step = 0
        val router = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = textProvider { setting, params ->
                when {
                    step == 0 && setting.id == p1.id -> throw java.io.IOException("transient")
                    step == 0 -> okResult(params, "fallback step")
                    setting.id == p2.id -> throw java.io.IOException("fallback down")
                    else -> okResult(params, "primary back")
                }
            },
            status = MutableStateFlow(null),
            task = "step",
            selectedModelId = null,
            conversationId = Uuid.random(),
            now = { now + 1_000L },
        )
        router.initializeSession()
        val first = router.completeStep(
            OpenAiBridgeRequest(m1.id.toString(), listOf(UIMessage.user("one")), emptyList(), 2_048, false),
        )
        assertEquals("fallback step", first.message.toText())
        step = 1
        val second = router.completeStep(
            OpenAiBridgeRequest(m1.id.toString(), listOf(UIMessage.user("two")), emptyList(), 2_048, false),
        )
        assertEquals("primary back", second.message.toText())
    }

    // Baixo: when exclusion would empty the pool (single route, one
    // transient failure), the route is retried as a last resort instead of
    // bricking the session.
    @Test
    fun singleRouteFailureDoesNotBrickSession() = runBlocking {
        val m1 = Model(modelId = "anthropic/claude-sonnet-4", displayName = "Only", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val p1 = provider("P1", m1)
        val settings = buildSettings(listOf(p1))
        var healthy = false
        val router = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = textProvider { _, params ->
                if (!healthy) throw java.io.IOException("transient")
                okResult(params, "recovered")
            },
            status = MutableStateFlow(null),
            task = "step",
            selectedModelId = null,
            conversationId = Uuid.random(),
            now = { now + 1_000L },
        )
        router.initializeSession()
        try {
            router.completeStep(
                OpenAiBridgeRequest(m1.id.toString(), listOf(UIMessage.user("one")), emptyList(), 2_048, false),
            )
            fail("the only route is down: the step must fail")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("Nenhuma IA gratuita"))
        }
        healthy = true
        val second = router.completeStep(
            OpenAiBridgeRequest(m1.id.toString(), listOf(UIMessage.user("two")), emptyList(), 2_048, false),
        )
        assertEquals("recovered", second.message.toText())
    }

    // Legado aprovado: a model-specific grant without modelTextId fails
    // closed in every scope (no silent backfill) until re-granted. In
    // modelos v2 the legacy record alone grants no provider trust.
    @Test
    fun legacyConsentWithoutModelTextIdFailsClosed() {
        val m = Model(modelId = "qwen/qwen3-coder", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val p = provider("P1", m)
        val granted = buildSettings(listOf(p))
        assertTrue(granted.hasProgrammingTrust(p))
        val legacy = granted.copy(
            freeRouter = granted.freeRouter.copy(
                providerTrusts = emptyList(),
                routeConsents = listOf(
                    RouteConsent(
                        providerId = p.id,
                        credentialId = p.resolvedCredentials().first().credentialId,
                        modelId = m.id,
                        modelTextId = null,
                        scopes = setOf(ConsentScope.PROBE, ConsentScope.CHAT, ConsentScope.PROGRAMMING),
                        grantedAt = now,
                    ),
                ),
            ),
        )
        assertTrue(!legacy.hasChatTrust(p))
        assertTrue(!legacy.hasChatTrust(p))
        assertTrue(!legacy.hasProgrammingTrust(p))
        assertTrue(
            legacy.rankProgrammingRoutes(ProgrammingRankingRequest(now = now + 1_000L)).routes.isEmpty(),
        )
        // Re-granting (which stamps the textual id) restores access.
        val regranted = legacy.withProviderTrust(p, chat = true, programming = true)
        assertTrue(regranted.hasProgrammingTrust(p))
    }
}
