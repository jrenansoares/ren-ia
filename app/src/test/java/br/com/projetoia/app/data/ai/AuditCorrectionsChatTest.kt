package br.com.projetoia.app.data.ai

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
import br.com.projetoia.app.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Post-audit corrections (Fases 1-3), Tarefa 2: Altos 3 and 6 plus chat
 * mediums (pin consent, exploration, name-pattern priors).
 */
class AuditCorrectionsChatTest {
    private fun makeRoute(
        providerName: String,
        modelId: String,
        provider: ProviderSetting.OpenAI? = null,
        meetsQualityFloor: Boolean = true,
        selectionReason: AutoSelectionReason? = AutoSelectionReason.BEST_AVAILABLE,
    ): FreeRoute {
        val model = Model(
            modelId = modelId,
            displayName = modelId,
            chatSupported = true,
            abilities = listOf(ModelAbility.TOOL),
        )
        val p = provider ?: ProviderSetting.OpenAI(
            name = providerName,
            baseUrl = "https://${providerName.lowercase()}.test/v1",
            apiKey = "fake-key-$providerName",
            models = listOf(model),
        )
        return FreeRoute(
            provider = p,
            model = model,
            toolsVerified = true,
            credentialId = "cred-${p.id}-$modelId",
            selectionReason = selectionReason,
            predictedTtftP75Ms = null,
            meetsQualityFloor = meetsQualityFloor,
        )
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
            ) = error("router must collect the stream, not generateText")

            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ) = flow { block(setting, params) }
        }
    }

    // Alto 3: a healthy generation longer than the failover deadline is not
    // cancelled once the first meaningful token arrived (compression case).
    @Test
    fun generateTextLongHealthyGenerationSurvivesTtftDeadline() = runBlocking {
        val route = makeRoute("Slow", "slow-model")
        val router = FreeRoutingProvider(
            resolve = streamProvider { _, _ ->
                emit(StreamChunk.TextDelta("t", "resumo "))
                delay(600L) // Far beyond the 300ms failover deadline, after commit.
                emit(StreamChunk.TextDelta("t", "completo"))
                emit(StreamChunk.Finish(finishReason = "stop"))
            },
            candidates = listOf(route),
            status = MutableStateFlow(null),
            totalFailoverDeadlineMs = 300L,
        )
        val result = router.generateText(
            route.provider,
            listOf(UIMessage.user("resuma")),
            TextGenerationParams(route.model),
        )
        assertEquals("resumo completo", result.message.toText())
    }

    // Alto 3: a hung leader fails over inside its per-attempt budget instead
    // of burning the whole total deadline alone (generateText path).
    @Test
    fun generateTextHungLeaderFailsOverWithinAttemptBudget() = runBlocking {
        val hung = makeRoute("Hung", "hung-model")
        val backup = makeRoute("Backup", "backup-model")
        val router = FreeRoutingProvider(
            resolve = streamProvider { setting, _ ->
                if (setting.id == hung.provider.id) {
                    delay(5_000L)
                    emit(StreamChunk.TextDelta("t", "too late"))
                } else {
                    emit(StreamChunk.TextDelta("t", "backup answer"))
                    emit(StreamChunk.Finish(finishReason = "stop"))
                }
            },
            candidates = listOf(hung, backup),
            status = MutableStateFlow(null),
            totalFailoverDeadlineMs = 900L,
        )
        val startedAt = System.currentTimeMillis()
        val result = router.generateText(
            hung.provider,
            listOf(UIMessage.user("hi")),
            TextGenerationParams(hung.model),
        )
        val elapsed = System.currentTimeMillis() - startedAt
        assertEquals("backup answer", result.message.toText())
        assertEquals(backup.model.id, router.activeModelId)
        assertTrue("failover took ${elapsed}ms, cold-start budget is 720ms of 900ms total", elapsed < 850L)
    }

    // Alto 3: same per-attempt cap on the streaming path.
    @Test
    fun streamHungLeaderFailsOverWithinAttemptBudget() = runBlocking {
        val hung = makeRoute("Hung", "hung-model")
        val backup = makeRoute("Backup", "backup-model")
        val router = FreeRoutingProvider(
            resolve = streamProvider { setting, _ ->
                if (setting.id == hung.provider.id) {
                    delay(5_000L)
                    emit(StreamChunk.TextDelta("t", "too late"))
                } else {
                    emit(StreamChunk.TextDelta("t", "backup answer"))
                    emit(StreamChunk.Finish(finishReason = "stop"))
                }
            },
            candidates = listOf(hung, backup),
            status = MutableStateFlow(null),
            totalFailoverDeadlineMs = 900L,
        )
        val startedAt = System.currentTimeMillis()
        val chunks = router.streamText(
            hung.provider,
            listOf(UIMessage.user("hi")),
            TextGenerationParams(hung.model),
        ).toList()
        val elapsed = System.currentTimeMillis() - startedAt
        assertEquals(
            "backup answer",
            chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
        )
        assertTrue("failover took ${elapsed}ms, cold-start budget is 720ms of 900ms total", elapsed < 850L)
    }

    // Alto 6: diversification never skips an above-floor route for a
    // below-floor route on another provider.
    @Test
    fun diversificationStaysAboveQualityFloor() = runBlocking {
        val provA = ProviderSetting.OpenAI(name = "ProvA", baseUrl = "https://a.test/v1", apiKey = "ka")
        val leader = makeRoute("ProvA", "a-leader", provider = provA)
        val secondAboveFloor = makeRoute("ProvA", "a-second", provider = provA)
        val belowFloorOtherProvider = makeRoute("ProvB", "b-weak", meetsQualityFloor = false)
        val attempted = mutableListOf<String>()
        val router = FreeRoutingProvider(
            resolve = streamProvider { _, params ->
                attempted += params.model.modelId
                if (params.model.modelId == "a-leader") {
                    throw me.rerere.ai.provider.ProviderHttpException(503)
                }
                emit(StreamChunk.TextDelta("t", "answer from ${params.model.modelId}"))
                emit(StreamChunk.Finish(finishReason = "stop"))
            },
            candidates = listOf(leader, secondAboveFloor, belowFloorOtherProvider),
            status = MutableStateFlow(null),
        )
        val chunks = router.streamText(
            leader.provider,
            listOf(UIMessage.user("hi")),
            TextGenerationParams(leader.model),
        ).toList()
        assertEquals(listOf("a-leader", "a-second"), attempted)
        assertEquals(
            "answer from a-second",
            chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
        )
    }

    // Alto 6: an invalid tool call after committed text is never emitted live.
    @Test
    fun invalidToolCallAfterCommitIsNeverEmitted() = runBlocking {
        val route = makeRoute("Mixed", "mixed-model")
        val observations = mutableListOf<RouteObservation>()
        val router = FreeRoutingProvider(
            resolve = streamProvider { _, _ ->
                emit(StreamChunk.TextDelta("t", "Let me calculate..."))
                emit(StreamChunk.ToolCallStart("c1", "calc"))
                emit(StreamChunk.ToolCallDelta("c1", inputDelta = "{not-json"))
                emit(StreamChunk.ToolCallEnd("c1"))
                emit(StreamChunk.Finish(finishReason = "tool_calls"))
            },
            candidates = listOf(route),
            status = MutableStateFlow(null),
            observe = { _, obs -> observations += obs },
        )
        val tool = me.rerere.ai.core.Tool(
            name = "calc",
            description = "Calculator",
            parameters = {
                me.rerere.ai.core.InputSchema.Obj(
                    properties = kotlinx.serialization.json.buildJsonObject {
                        put("x", kotlinx.serialization.json.buildJsonObject {
                            put("type", kotlinx.serialization.json.JsonPrimitive("integer"))
                        })
                    },
                    required = listOf("x"),
                )
            },
            execute = { emptyList() },
        )
        val chunks = router.streamText(
            route.provider,
            listOf(UIMessage.user("calc")),
            TextGenerationParams(route.model, tools = listOf(tool)),
        ).toList()
        assertTrue(chunks.any { it is StreamChunk.TextDelta })
        assertTrue("no tool-call chunk may be emitted before validation", chunks.none {
            it is StreamChunk.ToolCallStart || it is StreamChunk.ToolCallDelta || it is StreamChunk.ToolCallEnd
        })
        assertEquals(1, observations.size)
        assertEquals(FailureClass.INVALID_TOOL_CALL, observations.single().failureClass)
    }

    // Alto 6: with no declared tools, an invalid tool call still never
    // commits or emits; it fails over. A valid one is emitted after validation.
    @Test
    fun toolCallWithoutDeclaredToolsIsValidatedBeforeEmission() = runBlocking {
        val bad = makeRoute("Bad", "bad-model")
        val backup = makeRoute("Backup", "backup-model")
        val router = FreeRoutingProvider(
            resolve = streamProvider { setting, _ ->
                if (setting.id == bad.provider.id) {
                    emit(StreamChunk.ToolCallStart("c1", "mystery_tool"))
                    emit(StreamChunk.ToolCallDelta("c1", inputDelta = "{broken"))
                    emit(StreamChunk.ToolCallEnd("c1"))
                    emit(StreamChunk.Finish(finishReason = "tool_calls"))
                } else {
                    emit(StreamChunk.TextDelta("t", "backup answer"))
                    emit(StreamChunk.Finish(finishReason = "stop"))
                }
            },
            candidates = listOf(bad, backup),
            status = MutableStateFlow(null),
        )
        val chunks = router.streamText(
            bad.provider,
            listOf(UIMessage.user("hi")),
            TextGenerationParams(bad.model),
        ).toList()
        assertEquals(
            "backup answer",
            chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
        )
        assertTrue(chunks.none { it is StreamChunk.ToolCallStart })

        val valid = makeRoute("Valid", "valid-model")
        val validRouter = FreeRoutingProvider(
            resolve = streamProvider { _, _ ->
                emit(StreamChunk.ToolCallStart("c9", "mystery_tool"))
                emit(StreamChunk.ToolCallDelta("c9", inputDelta = """{"x":1}"""))
                emit(StreamChunk.ToolCallEnd("c9"))
                emit(StreamChunk.Finish(finishReason = "tool_calls"))
            },
            candidates = listOf(valid),
            status = MutableStateFlow(null),
        )
        val validChunks = validRouter.streamText(
            valid.provider,
            listOf(UIMessage.user("hi")),
            TextGenerationParams(valid.model),
        ).toList()
        assertEquals(1, validChunks.filterIsInstance<StreamChunk.ToolCallStart>().size)
        assertEquals(1, validChunks.filterIsInstance<StreamChunk.ToolCallEnd>().size)
    }

    // Medium: pin/manual executes the CHAT-consented credential, not the
    // first key of the multi-key field; with consent required and none
    // consented it fails closed (null -> visible error), never swapping model.
    @Test
    fun pinnedExecutionUsesConsentedCredentialNotFirstKey() {
        val model = Model(modelId = "pinned-model", chatSupported = true, contextLength = 65_536)
        val provider = ProviderSetting.OpenAI(
            name = "Multi",
            baseUrl = "https://multi.test/v1",
            apiKey = "fake-key-one, fake-key-two",
            models = listOf(model),
        )
        val second = provider.resolvedCredentials()[1]
        val consented = Settings(providers = listOf(provider))
            .grantConsentToCredentials(provider, setOf(second.credentialId), listOf(model), setOf(ConsentScope.CHAT))

        val copy = consented.explicitProviderCopy(provider, model, ConsentScope.CHAT, requireConsent = true)
        assertEquals("fake-key-two", (copy as ProviderSetting.OpenAI).apiKey)

        // No consented credential + consent required -> fail closed.
        val unconsented = Settings(providers = listOf(provider))
        assertNull(
            unconsented.explicitProviderCopy(provider, model, ConsentScope.CHAT, requireConsent = true),
        )
        // CHAT consent never substitutes PROGRAMMING consent.
        assertNull(
            consented.explicitProviderCopy(provider, model, ConsentScope.PROGRAMMING, requireConsent = true),
        )
        // Purely manual configuration (free policy off) still prefers the
        // consented credential, and only then the first configured key.
        assertEquals(
            "fake-key-two",
            (consented.explicitProviderCopy(provider, model) as ProviderSetting.OpenAI).apiKey,
        )
        assertEquals(
            "fake-key-one",
            (unconsented.explicitProviderCopy(provider, model) as ProviderSetting.OpenAI).apiKey,
        )
    }

    // Medium (exploration): SIMPLE floor is 35 per spec, and a short
    // follow-up after a complex context is not SIMPLE.
    @Test
    fun simpleFloorIs35AndContinuaAfterComplexContextIsNotSimple() {
        assertEquals(35, CHAT_SIMPLE_QUALITY_FLOOR)
        assertEquals(35, ChatRequestComplexity.SIMPLE.qualityFloor())
        val complexContext = listOf(
            UIMessage.user("Faça uma análise profunda da arquitetura distribuída e dos trade-offs de concorrência e deadlock."),
            UIMessage(
                role = me.rerere.ai.core.MessageRole.ASSISTANT,
                parts = listOf(me.rerere.ai.ui.UIMessagePart.Text("Segue a análise...")),
            ),
            UIMessage.user("continua"),
        )
        assertEquals(
            ChatRequestComplexity.COMPLEX,
            classifyChatRequestComplexity(task = "continua", contextMessages = complexContext),
        )
        // Without the complex context the same follow-up is simple.
        assertEquals(
            ChatRequestComplexity.SIMPLE,
            classifyChatRequestComplexity(task = "continua"),
        )
    }

    // Medium (exploration): the explored route leads only the first step of
    // the turn; the next step returns to the ranked leader.
    @Test
    fun explorationDoesNotPersistAcrossSteps() = runBlocking {
        val explored = makeRoute("Explored", "explored-model", selectionReason = AutoSelectionReason.EXPLORATION)
        val leader = makeRoute("Leader", "leader-model")
        val attempted = mutableListOf<String>()
        val router = FreeRoutingProvider(
            resolve = streamProvider { _, params ->
                attempted += params.model.modelId
                emit(StreamChunk.TextDelta("t", "answer from ${params.model.modelId}"))
                emit(StreamChunk.Finish(finishReason = "stop"))
            },
            candidates = listOf(explored, leader),
            status = MutableStateFlow(null),
        )
        router.streamText(explored.provider, listOf(UIMessage.user("oi")), TextGenerationParams(explored.model)).toList()
        router.streamText(explored.provider, listOf(UIMessage.user("continua")), TextGenerationParams(explored.model)).toList()
        assertEquals(listOf("explored-model", "leader-model"), attempted)
    }

    // Review item 2: without a measured TTFT the budget uses the cold-start
    // estimate (2.2s -> 4.4s), never 0 collapsing to the 3s floor; measured
    // predictions keep the spec 15.1 formula and caps.
    @Test
    fun attemptBudgetUsesColdStartEstimateWhenUnmeasured() {
        assertEquals(4_400L, failoverAttemptBudgetMs(null, 10_000L, FAILOVER_TOTAL_DEADLINE_MS))
        assertEquals(
            4_400L,
            failoverAttemptBudgetMs(COLD_START_GENERAL_TTFT_MS, 10_000L, FAILOVER_TOTAL_DEADLINE_MS),
        )
        assertEquals(3_000L, failoverAttemptBudgetMs(500.0, 10_000L, FAILOVER_TOTAL_DEADLINE_MS))
        assertEquals(8_000L, failoverAttemptBudgetMs(10_000.0, 10_000L, FAILOVER_TOTAL_DEADLINE_MS))
        assertEquals(2_000L, failoverAttemptBudgetMs(null, 2_000L, FAILOVER_TOTAL_DEADLINE_MS))
    }

    // Review item 2: ranking routes carry the cold-start estimate (not null)
    // when nothing was measured, while ttftMeasured stays false for labels.
    @Test
    fun rankedRoutesCarryColdStartEstimateWhenUnmeasured() {
        val now = 30_000_000L
        val model = Model(modelId = "deepseek/deepseek-r1", displayName = "DeepSeek R1", chatSupported = true)
        val provider = ProviderSetting.OpenAI(
            name = "ColdAPI",
            baseUrl = "https://cold.test/v1",
            apiKey = "fake-key",
            models = listOf(model),
        )
        var settings = Settings(
            providers = listOf(provider),
            freeRouter = br.com.projetoia.app.data.datastore.FreeRouterSettings(
                enabled = true,
                approvedModelIds = listOf(model.id),
                selectionMode = ModelSelectionMode.AUTO,
            ),
        )
        settings = settings.grantConsent(provider, listOf(model), setOf(ConsentScope.PROBE, ConsentScope.CHAT))
        provider.resolvedCredentials().forEach { cred ->
            settings = settings.recordModelCheck(
                ModelCheck(
                    providerId = provider.id,
                    modelId = model.id,
                    fingerprint = modelCheckFingerprint(cred.provider, model),
                    checkedAt = now,
                    durationMs = 100L,
                    status = ModelCheckStatus.OK,
                    credentialId = cred.credentialId,
                ),
            )
        }
        val decision = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "Oi",
                selectionMode = ModelSelectionMode.AUTO,
                now = now + 1_000L,
                explorationRoll = 0.9,
            ),
        )
        assertEquals(false, decision.selected!!.breakdown.ttftMeasured)
        assertEquals(COLD_START_GENERAL_TTFT_MS, decision.routes.single().predictedTtftP75Ms!!, 0.001)
    }

    // Review item 3: Programming uses its own spec 15.2 budget/deadline
    // (120s per attempt, 300s per step), never the chat formula that capped
    // the 2.5s default prediction at ~5s.
    @Test
    fun programmingBudgetAndDeadlineFollowSpec152() {
        assertEquals(300_000L, defaultFailoverDeadlineMs(TelemetryMode.PROGRAMMING))
        assertEquals(10_000L, defaultFailoverDeadlineMs(TelemetryMode.CHAT))
        val step = PROGRAMMING_STEP_DEADLINE_MS
        // Default prediction (2.5s) gets the 30s floor, not ~5s.
        assertEquals(30_000L, failoverAttemptBudgetMs(2_500.0, step, step, TelemetryMode.PROGRAMMING))
        // Historical total latency drives the budget up to the 120s cap.
        assertEquals(90_000L, failoverAttemptBudgetMs(45_000.0, step, step, TelemetryMode.PROGRAMMING))
        assertEquals(120_000L, failoverAttemptBudgetMs(100_000.0, step, step, TelemetryMode.PROGRAMMING))
        assertEquals(20_000L, failoverAttemptBudgetMs(45_000.0, 20_000L, step, TelemetryMode.PROGRAMMING))
        // Chat keeps the spec 15.1 formula for the same prediction.
        assertEquals(5_000L, failoverAttemptBudgetMs(2_500.0, 10_000L, FAILOVER_TOTAL_DEADLINE_MS))
    }

    // Review item 3 (behavior): a native Programming leader silent for 6s
    // before its first token is not failed over by the old ~5s chat cap.
    @Test
    fun programmingLeaderSurvivesPastChatBudget() = runBlocking {
        val leader = makeRoute("Coder", "coder-model").copy(predictedTtftP75Ms = 2_500.0)
        val backup = makeRoute("Backup", "backup-model")
        val attempted = mutableListOf<String>()
        val router = FreeRoutingProvider(
            resolve = streamProvider { _, params ->
                attempted += params.model.modelId
                if (params.model.modelId == "coder-model") {
                    delay(6_000L)
                    emit(StreamChunk.TextDelta("t", "coder answer"))
                    emit(StreamChunk.Finish(finishReason = "stop"))
                } else {
                    emit(StreamChunk.TextDelta("t", "backup answer"))
                    emit(StreamChunk.Finish(finishReason = "stop"))
                }
            },
            candidates = listOf(leader, backup),
            status = MutableStateFlow(null),
            mode = TelemetryMode.PROGRAMMING,
        )
        val chunks = router.streamText(
            leader.provider,
            listOf(UIMessage.user("implement it")),
            TextGenerationParams(leader.model),
        ).toList()
        assertEquals(listOf("coder-model"), attempted)
        assertEquals(
            "coder answer",
            chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
        )
    }

    // Review item 1: reasoning progress renews the inactivity watchdog; a
    // long reasoning phase outliving the whole failover deadline is not
    // cancelled while chunks keep arriving (stream path, buffered pre-commit).
    @Test
    fun reasoningProgressRenewsWatchdogPastDeadline() = runBlocking {
        val leader = makeRoute("Thinker", "thinker-model")
        val backup = makeRoute("Backup", "backup-model")
        val attempted = mutableListOf<String>()
        val router = FreeRoutingProvider(
            resolve = streamProvider { _, params ->
                attempted += params.model.modelId
                if (params.model.modelId == "thinker-model") {
                    repeat(6) {
                        delay(200L)
                        emit(StreamChunk.ReasoningDelta("r", "thinking "))
                    }
                    emit(StreamChunk.TextDelta("t", "leader answer"))
                    emit(StreamChunk.Finish(finishReason = "stop"))
                } else {
                    emit(StreamChunk.TextDelta("t", "backup answer"))
                    emit(StreamChunk.Finish(finishReason = "stop"))
                }
            },
            candidates = listOf(leader, backup),
            status = MutableStateFlow(null),
            totalFailoverDeadlineMs = 900L,
        )
        val chunks = router.streamText(
            leader.provider,
            listOf(UIMessage.user("hard question")),
            TextGenerationParams(leader.model),
        ).toList()
        assertEquals(listOf("thinker-model"), attempted)
        assertEquals(
            "leader answer",
            chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
        )
    }

    // Review item 1: tool-call argument deltas are progress too; a large tool
    // call streaming its arguments past the deadline commits once validated.
    @Test
    fun toolArgumentProgressRenewsWatchdogPastDeadline() = runBlocking {
        val leader = makeRoute("Coder", "coder-model")
        val backup = makeRoute("Backup", "backup-model")
        val attempted = mutableListOf<String>()
        val router = FreeRoutingProvider(
            resolve = streamProvider { _, params ->
                attempted += params.model.modelId
                if (params.model.modelId == "coder-model") {
                    emit(StreamChunk.ToolCallStart("c1", "write_file"))
                    repeat(6) {
                        delay(200L)
                        emit(StreamChunk.ToolCallDelta("c1", inputDelta = "{\"part$it\":1,"))
                    }
                    emit(StreamChunk.ToolCallDelta("c1", inputDelta = "\"done\":true}"))
                    emit(StreamChunk.ToolCallEnd("c1"))
                    emit(StreamChunk.Finish(finishReason = "tool_calls"))
                } else {
                    emit(StreamChunk.TextDelta("t", "backup answer"))
                    emit(StreamChunk.Finish(finishReason = "stop"))
                }
            },
            candidates = listOf(leader, backup),
            status = MutableStateFlow(null),
            totalFailoverDeadlineMs = 900L,
        )
        val chunks = router.generateText(
            leader.provider,
            listOf(UIMessage.user("write it")),
            TextGenerationParams(leader.model),
        )
        assertEquals(listOf("coder-model"), attempted)
        assertTrue(chunks.message.parts.any { it is me.rerere.ai.ui.UIMessagePart.Tool })
    }

    // Review item 1: post-commit silence in generateText dies on the
    // inactivity ceiling and fails over instead of holding the lease; a
    // committed generation that keeps streaming past that ceiling survives.
    @Test
    fun generateTextPostCommitSilenceFailsOverButProgressSurvives() = runBlocking {
        val hung = makeRoute("Hung", "hung-model")
        val backup = makeRoute("Backup", "backup-model")
        val router = FreeRoutingProvider(
            resolve = streamProvider { _, params ->
                if (params.model.modelId == "hung-model") {
                    emit(StreamChunk.TextDelta("t", "partial "))
                    delay(5_000L)
                    emit(StreamChunk.TextDelta("t", "too late"))
                } else {
                    emit(StreamChunk.TextDelta("t", "backup answer"))
                    emit(StreamChunk.Finish(finishReason = "stop"))
                }
            },
            candidates = listOf(hung, backup),
            status = MutableStateFlow(null),
            postCommitInactivityMs = 300L,
        )
        val startedAt = System.currentTimeMillis()
        val result = router.generateText(
            hung.provider,
            listOf(UIMessage.user("hi")),
            TextGenerationParams(hung.model),
        )
        assertEquals("backup answer", result.message.toText())
        assertTrue(
            "post-commit silence must die near 300ms, not hold the lease",
            System.currentTimeMillis() - startedAt < 2_000L,
        )

        val steady = makeRoute("Steady", "steady-model")
        val steadyRouter = FreeRoutingProvider(
            resolve = streamProvider { _, _ ->
                repeat(6) {
                    emit(StreamChunk.TextDelta("t", "chunk$it "))
                    delay(200L)
                }
                emit(StreamChunk.Finish(finishReason = "stop"))
            },
            candidates = listOf(steady),
            status = MutableStateFlow(null),
            postCommitInactivityMs = 300L,
        )
        val steadyResult = steadyRouter.generateText(
            steady.provider,
            listOf(UIMessage.user("hi")),
            TextGenerationParams(steady.model),
        )
        assertEquals("chunk0 chunk1 chunk2 chunk3 chunk4 chunk5 ", steadyResult.message.toText())
    }

    // Review item 4: a below-floor preferred route (previous step's winner)
    // does not lead the next step when an above-floor route is available;
    // with no above-floor route it keeps leading.
    @Test
    fun belowFloorPreferredDoesNotLeadOverAboveFloorRoute() = runBlocking {
        val weak = makeRoute("Weak", "weak-model", meetsQualityFloor = false)
        val strong = makeRoute("Strong", "strong-model")
        val attempted = mutableListOf<String>()
        val router = FreeRoutingProvider(
            resolve = streamProvider { _, params ->
                attempted += params.model.modelId
                emit(StreamChunk.TextDelta("t", "answer from ${params.model.modelId}"))
                emit(StreamChunk.Finish(finishReason = "stop"))
            },
            candidates = listOf(weak, strong),
            status = MutableStateFlow(null),
        )
        // First step: weak leads by candidate order and becomes preferred.
        router.streamText(weak.provider, listOf(UIMessage.user("oi")), TextGenerationParams(weak.model)).toList()
        // Next step: strong (above floor) leads despite weak being preferred.
        router.streamText(weak.provider, listOf(UIMessage.user("continua")), TextGenerationParams(weak.model)).toList()
        assertEquals(listOf("weak-model", "strong-model"), attempted)

        val weakA = makeRoute("WeakA", "weak-a", meetsQualityFloor = false)
        val weakB = makeRoute("WeakB", "weak-b", meetsQualityFloor = false)
        val attemptedWeak = mutableListOf<String>()
        val weakRouter = FreeRoutingProvider(
            resolve = streamProvider { _, params ->
                attemptedWeak += params.model.modelId
                emit(StreamChunk.TextDelta("t", "answer from ${params.model.modelId}"))
                emit(StreamChunk.Finish(finishReason = "stop"))
            },
            candidates = listOf(weakB, weakA),
            status = MutableStateFlow(null),
        )
        weakRouter.streamText(weakB.provider, listOf(UIMessage.user("oi")), TextGenerationParams(weakB.model)).toList()
        weakRouter.streamText(weakB.provider, listOf(UIMessage.user("continua")), TextGenerationParams(weakB.model)).toList()
        // No above-floor route exists: preferred continuity still applies.
        assertEquals(listOf("weak-b", "weak-b"), attemptedWeak)
    }

    // Medium (priors): unevidenced name patterns stay below the quality
    // floors; evidenced families keep their versioned catalog scores.
    @Test
    fun namePatternPriorsDoNotClearFloorsWithoutEvidence() {
        val prov = ProviderSetting.OpenAI(
            name = "Priors",
            baseUrl = "https://priors.test/v1",
            apiKey = "fake-key",
            models = emptyList(),
        )
        fun prior(modelId: String) = baseQualityPrior(prov, Model(modelId = modelId, chatSupported = true))

        // Generic patterns and unknown small-variant suffixes: below
        // moderate (55), complex (70) and programming (60) floors. A suffix
        // variant never inherits the flagship prior by substring.
        for (modelId in listOf(
            "qwen/qwen-coder-x",
            "google/gemini-3-ultra-x",
            "deepseek/deepseek-r1-distill-qwen-32b",
            "deepseek/deepseek-r1-distill-llama-70b",
            "qwen/qwen3-coder-mini",
            "google/gemini-3-pro-mini",
            "google/gemini-3-flash",
            "anthropic/claude-sonnet-lite",
            "deepseek/deepseek-r1-lite",
            "meta-llama/llama-3.3-70b-mini",
        )) {
            val p = prior(modelId)
            assertTrue("$modelId chat ${p.chatScore} must stay below floors", p.chatScore < 55)
            assertTrue("$modelId coding ${p.codingScore} must stay below floors", p.codingScore < 60)
        }
        // gemini-3-flash is not an evidenced tier: it must not clear the
        // complex (70) or programming (60) floors.
        assertTrue(prior("google/gemini-3-flash").chatScore < 70)
        assertTrue(prior("google/gemini-3-flash").codingScore < 60)
        // Evidenced families keep catalog scores.
        assertEquals(82, prior("qwen/qwen3-coder:free").chatScore)
        assertEquals(82, prior("qwen/qwen2.5-coder-32b-instruct").chatScore)
        assertEquals(88, prior("google/gemini-3-pro").chatScore)
        assertEquals(73, prior("google/gemini-2.5-flash").chatScore)
        assertEquals(85, prior("deepseek/deepseek-r1").chatScore)
        // Evidenced small models keep their catalog scores.
        assertEquals(56, prior("openai/gpt-5-mini").chatScore)
        assertEquals(54, prior("google/gemini-2.5-flash-lite").chatScore)
    }
}
