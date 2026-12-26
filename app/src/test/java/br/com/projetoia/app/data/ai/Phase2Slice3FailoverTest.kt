package br.com.projetoia.app.data.ai

import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderHttpException
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class Phase2Slice3FailoverTest {
    private fun makeRoute(
        providerName: String,
        modelId: String,
        provider: ProviderSetting.OpenAI? = null,
        tools: Boolean = true,
    ): FreeRoute {
        val model = Model(
            modelId = modelId,
            displayName = modelId,
            chatSupported = true,
            abilities = if (tools) listOf(ModelAbility.TOOL) else emptyList(),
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
            toolsVerified = tools,
            credentialId = "cred-${p.id}",
            selectionReason = AutoSelectionReason.FASTEST_MEASURED,
            predictedTtftP75Ms = 350.0,
        )
    }

    private fun calcTool(): Tool = Tool(
        name = "calc",
        description = "Calculator",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    putJsonObject("x") { put("type", "integer") }
                },
                required = listOf("x"),
            )
        },
        execute = { emptyList() },
    )

    @Test
    fun failoverCapsAtThreeAttemptsAndDiversifiesAcrossProviders() = runBlocking {
        val provA = ProviderSetting.OpenAI(name = "ProvA", baseUrl = "https://a.test/v1", apiKey = "ka")
        val a1 = makeRoute("ProvA", "a-model-1", provider = provA)
        val a2 = makeRoute("ProvA", "a-model-2", provider = provA)
        val b1 = makeRoute("ProvB", "b-model-1")
        val c1 = makeRoute("ProvC", "c-model-1")
        val d1 = makeRoute("ProvD", "d-model-1")

        val attemptedModels = mutableListOf<String>()
        val router = FreeRoutingProvider(
            resolve = {
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = error("unused")
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow<StreamChunk> {
                        attemptedModels += params.model.modelId
                        throw ProviderHttpException(503)
                    }
                }
            },
            candidates = listOf(a1, a2, b1, c1, d1),
            status = MutableStateFlow(null),
        )

        try {
            router.streamText(a1.provider, listOf(UIMessage.user("hi")), TextGenerationParams(a1.model)).toList()
            fail("Expected failure after 3 attempts")
        } catch (_: IllegalStateException) {
            // Expected
        }

        assertEquals(MAX_FAILOVER_ATTEMPTS, attemptedModels.size)
        // Diversified across ProvA -> ProvB -> ProvC, skipping a-model-2 on ProvA and stopping before ProvD.
        assertEquals(listOf("a-model-1", "b-model-1", "c-model-1"), attemptedModels)
    }

    @Test
    fun failoverRespectsTenSecondTotalDeadlineAndDoesNotKillCommittedStreams() = runBlocking {
        val r1 = makeRoute("Prov1", "m1")
        val r2 = makeRoute("Prov2", "m2")
        val r3 = makeRoute("Prov3", "m3")

        // Deterministic fake clock: attempt 1 burns 6s and fails; attempt 2 burns 5s (total 11s > 10s) -> attempt 3 never starts.
        val clockNanos = AtomicLong(1_000_000_000L)
        val attempts = mutableListOf<String>()
        val observations = mutableListOf<RouteObservation>()
        val deadlineRouter = FreeRoutingProvider(
            resolve = {
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = error("unused")
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow<StreamChunk> {
                        attempts += params.model.modelId
                        if (params.model.modelId == "m1") {
                            clockNanos.addAndGet(6_000L * 1_000_000L)
                            throw IOException("slow failure")
                        } else {
                            clockNanos.addAndGet(5_000L * 1_000_000L)
                            throw IOException("second slow failure")
                        }
                    }
                }
            },
            candidates = listOf(r1, r2, r3),
            status = MutableStateFlow(null),
            observe = { _, obs -> observations += obs },
            clockNanos = clockNanos::get,
            totalFailoverDeadlineMs = FAILOVER_TOTAL_DEADLINE_MS,
        )

        try {
            deadlineRouter.streamText(r1.provider, listOf(UIMessage.user("hi")), TextGenerationParams(r1.model)).toList()
            fail("Expected deadline exhaustion")
        } catch (_: IllegalStateException) {
            // Expected
        }
        assertEquals(listOf("m1", "m2"), attempts)
        assertEquals(2, observations.size)

        // Real pre-commit timeout triggers failover, while post-commit streaming continues past the deadline.
        val hanging = makeRoute("Hang", "hang-model")
        val slowAfterCommit = makeRoute("SlowCommit", "commit-model")
        val timeoutRouter = FreeRoutingProvider(
            resolve = { setting ->
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = error("unused")
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow<StreamChunk> {
                        if (setting.id == hanging.provider.id) {
                            delay(5_000L) // Exceeds short test deadline before committing
                            emit(StreamChunk.TextDelta("t", "too late"))
                        } else {
                            emit(StreamChunk.TextDelta("t", "first "))
                            delay(250L) // Longer than test deadline, but already committed!
                            emit(StreamChunk.TextDelta("t", "second"))
                            emit(StreamChunk.Finish(finishReason = "stop"))
                        }
                    }
                }
            },
            candidates = listOf(hanging, slowAfterCommit),
            status = MutableStateFlow(null),
            totalFailoverDeadlineMs = 150L,
        )
        // With 150ms total deadline and 5000ms hang, hanging times out and uses full budget.
        // Now test split budget: hanging fails after 60ms via timeout, backup commits immediately and finishes after 250ms!
        val splitTimeoutObs = mutableListOf<RouteObservation>()
        val splitRouter = FreeRoutingProvider(
            resolve = { setting ->
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = error("unused")
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow<StreamChunk> {
                        if (setting.id == hanging.provider.id) {
                            delay(40L)
                            throw IOException("connect reset")
                        } else {
                            emit(StreamChunk.TextDelta("t", "first "))
                            delay(250L) // Exceeds 150ms failover deadline AFTER commit -> must NOT be killed!
                            emit(StreamChunk.TextDelta("t", "second"))
                            emit(StreamChunk.Finish(finishReason = "stop"))
                        }
                    }
                }
            },
            candidates = listOf(hanging, slowAfterCommit),
            status = MutableStateFlow(null),
            observe = { _, obs -> splitTimeoutObs += obs },
            totalFailoverDeadlineMs = 150L,
        )
        val chunks = splitRouter.streamText(hanging.provider, listOf(UIMessage.user("hi")), TextGenerationParams(hanging.model)).toList()
        val combinedText = chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("first second", combinedText)
        assertEquals(slowAfterCommit.model.id, splitRouter.activeModelId)
        assertEquals(AutoSelectionReason.FALLBACK_AFTER_FAILURE, splitRouter.activeSelectionReason)

        // Confirm pure hang hits TimeoutCancellationException and throws cleanly (not hanging 5s).
        try {
            timeoutRouter.streamText(hanging.provider, listOf(UIMessage.user("hi")), TextGenerationParams(hanging.model)).toList()
            fail("Expected timeout failure")
        } catch (_: IllegalStateException) {
            // Expected
        }
    }

    @Test
    fun replaceableAttemptNeverEmitsPartialReasoningUsageOrMetadataBeforeFailover() = runBlocking {
        val r1 = makeRoute("Leaker", "leaker-model")
        val r2 = makeRoute("Clean", "clean-model")
        val status = MutableStateFlow<String?>(null)
        val router = FreeRoutingProvider(
            resolve = { setting ->
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = error("unused")
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow<StreamChunk> {
                        if (setting.id == r1.provider.id) {
                            emit(StreamChunk.Usage(TokenUsage(promptTokens = 99, completionTokens = 12, totalTokens = 111)))
                            emit(StreamChunk.ReasoningStart("r1"))
                            emit(StreamChunk.ReasoningDelta("r1", "partial secret thought from failed attempt"))
                            emit(StreamChunk.ReasoningEnd("r1"))
                            emit(StreamChunk.TextStart("t1"))
                            emit(StreamChunk.TextDelta("t1", "   \n"))
                            // Ends with no meaningful output (or throws network error) -> replaceable!
                            emit(StreamChunk.Finish(finishReason = "stop"))
                        } else {
                            emit(StreamChunk.TextStart("t2"))
                            emit(StreamChunk.TextDelta("t2", "clean final answer"))
                            emit(StreamChunk.TextEnd("t2"))
                            emit(StreamChunk.Finish(finishReason = "stop"))
                        }
                    }
                }
            },
            candidates = listOf(r1, r2),
            status = status,
        )

        val emitted = router.streamText(r1.provider, listOf(UIMessage.user("hi")), TextGenerationParams(r1.model)).toList()
        assertFalse(
            "No partial reasoning from replaceable attempt may leak downstream",
            emitted.any { it is StreamChunk.ReasoningDelta },
        )
        assertFalse(
            "No Usage chunk from failed replaceable attempt may leak downstream",
            emitted.any { it is StreamChunk.Usage },
        )
        assertEquals(
            "clean final answer",
            emitted.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
        )
        assertEquals(r2.model.id, router.activeModelId)
        assertEquals(AutoSelectionReason.FALLBACK_AFTER_FAILURE, router.activeSelectionReason)
        assertTrue(status.value.orEmpty().contains("Clean"))
    }

    @Test
    fun invalidToolCallNeverCountsAsSuccessAndFailsOverCleanlyWhenReplaceable() = runBlocking {
        val tool = calcTool()
        val rUnknownTool = makeRoute("Bad1", "bad-unknown-tool")
        val rMalformedJson = makeRoute("Bad2", "bad-malformed-json")
        val rValid = makeRoute("Good", "good-tool-model")

        val observations = mutableListOf<Pair<String, RouteObservation>>()
        val router = FreeRoutingProvider(
            resolve = { setting ->
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = error("unused")
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow<StreamChunk> {
                        when (setting.id) {
                            rUnknownTool.provider.id -> {
                                emit(StreamChunk.ToolCallStart("c1", "hallucinated_tool"))
                                emit(StreamChunk.ToolCallDelta("c1", inputDelta = """{"x":1}"""))
                                emit(StreamChunk.ToolCallEnd("c1"))
                                emit(StreamChunk.Finish(finishReason = "tool_calls"))
                            }
                            rMalformedJson.provider.id -> {
                                emit(StreamChunk.ToolCallStart("c2", "calc"))
                                emit(StreamChunk.ToolCallDelta("c2", inputDelta = """{"x": broken"""))
                                emit(StreamChunk.ToolCallEnd("c2"))
                                emit(StreamChunk.Finish(finishReason = "tool_calls"))
                            }
                            else -> {
                                emit(StreamChunk.ToolCallStart("c3", "calc"))
                                emit(StreamChunk.ToolCallDelta("c3", inputDelta = """{"x":42}"""))
                                emit(StreamChunk.ToolCallEnd("c3"))
                                emit(StreamChunk.Finish(finishReason = "tool_calls"))
                            }
                        }
                    }
                }
            },
            candidates = listOf(rUnknownTool, rMalformedJson, rValid),
            status = MutableStateFlow(null),
            observe = { route, obs -> observations += route.model.modelId to obs },
        )

        val chunks = router.streamText(
            rUnknownTool.provider,
            listOf(UIMessage.user("compute 42")),
            TextGenerationParams(rUnknownTool.model, tools = listOf(tool)),
        ).toList()

        // Only the valid tool call from attempt 3 reached downstream!
        val starts = chunks.filterIsInstance<StreamChunk.ToolCallStart>()
        assertEquals(1, starts.size)
        assertEquals("calc", starts.single().toolName)
        assertEquals("c3", starts.single().id)
        assertEquals(rValid.model.id, router.activeModelId)

        assertEquals(3, observations.size)
        assertFalse(observations[0].second.succeeded)
        assertEquals(FailureClass.INVALID_TOOL_CALL, observations[0].second.failureClass)
        assertFalse(observations[1].second.succeeded)
        assertEquals(FailureClass.INVALID_TOOL_CALL, observations[1].second.failureClass)
        assertTrue(observations[2].second.succeeded)

        // Non-streaming generateText also rejects missing required tool argument and fails over.
        val genObs = mutableListOf<RouteObservation>()
        val genRouter = FreeRoutingProvider(
            resolve = { setting ->
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = error("unused")
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) =
                        if (setting.id == rUnknownTool.provider.id) {
                            TextGenerationResult(
                                "id1",
                                rUnknownTool.model.modelId,
                                UIMessage(
                                    role = MessageRole.ASSISTANT,
                                    parts = listOf(UIMessagePart.Tool("c1", "calc", "{}")), // missing required "x"
                                ),
                            )
                        } else {
                            TextGenerationResult(
                                "id2",
                                rValid.model.modelId,
                                UIMessage(
                                    role = MessageRole.ASSISTANT,
                                    parts = listOf(UIMessagePart.Tool("c2", "calc", """{"x":7}""")),
                                ),
                            )
                        }
                }
            },
            candidates = listOf(rUnknownTool, rValid),
            status = MutableStateFlow(null),
            observe = { _, obs -> genObs += obs },
        )
        val genResult = genRouter.generateText(
            rUnknownTool.provider,
            listOf(UIMessage.user("compute 7")),
            TextGenerationParams(rUnknownTool.model, tools = listOf(tool)),
        )
        assertEquals(rValid.model.id, genRouter.activeModelId)
        assertEquals("""{"x":7}""", (genResult.message.parts.single() as UIMessagePart.Tool).input)
        assertEquals(2, genObs.size)
        assertFalse(genObs[0].succeeded)
        assertEquals(FailureClass.INVALID_TOOL_CALL, genObs[0].failureClass)
        assertTrue(genObs[1].succeeded)
    }

    @Test
    fun invalidToolCallAfterCommittedTextNeverCountsAsSuccessAndNeverReplaysText() = runBlocking {
        val tool = calcTool()
        val r1 = makeRoute("Mixed", "mixed-model")
        val r2 = makeRoute("Backup", "backup-model")
        val obs = mutableListOf<RouteObservation>()
        var calls = 0
        val router = FreeRoutingProvider(
            resolve = {
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = error("unused")
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow<StreamChunk> {
                        calls++
                        emit(StreamChunk.TextDelta("t1", "Let me calculate..."))
                        emit(StreamChunk.ToolCallStart("c1", "calc"))
                        emit(StreamChunk.ToolCallDelta("c1", inputDelta = "{not-json"))
                        emit(StreamChunk.ToolCallEnd("c1"))
                        emit(StreamChunk.Finish(finishReason = "tool_calls"))
                    }
                }
            },
            candidates = listOf(r1, r2),
            status = MutableStateFlow(null),
            observe = { _, o -> obs += o },
        )

        val chunks = router.streamText(
            r1.provider,
            listOf(UIMessage.user("calc")),
            TextGenerationParams(r1.model, tools = listOf(tool)),
        ).toList()

        assertEquals(1, calls) // Never replayed after text was already committed
        assertTrue(chunks.any { it is StreamChunk.TextDelta && it.text == "Let me calculate..." })
        assertEquals(1, obs.size)
        assertFalse("Invalid tool call must never count as success", obs.single().succeeded)
        assertEquals(FailureClass.INVALID_TOOL_CALL, obs.single().failureClass)
    }
}
