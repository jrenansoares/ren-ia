package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderHttpException
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import org.junit.Test

/**
 * Audit corrections (Fases 1-3), Tarefa 4: Alto 5 — estimated context enters
 * chat/compression ranking and OpenCode failover.
 */
class AuditCorrectionsContextTest {
    private val now = 1_800_700_000_000L

    private fun chatSettings(models: List<Model>): Pair<Settings, ProviderSetting.OpenAI> {
        val provider = ProviderSetting.OpenAI(
            name = "CtxAPI",
            baseUrl = "https://ctx.test/v1",
            apiKey = "fake-ctx-key",
            models = models,
        )
        var settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(
                enabled = true,
                approvedModelIds = models.map { it.id },
                selectionMode = ModelSelectionMode.AUTO,
            ),
        ).grantConsent(provider, models, setOf(ConsentScope.PROBE, ConsentScope.CHAT))
        val cred = provider.resolvedCredentials().single()
        models.forEach { model ->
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
        return settings to provider
    }

    @Test
    fun estimateCountsHistorySystemToolsAndAttachmentsWithMargin() {
        val history = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("a".repeat(4_000)))),
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Image(url = "file:///tmp/img.png")),
            ),
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(
                    UIMessagePart.Document(url = "file:///tmp/doc.txt", fileName = "doc.txt"),
                ),
            ),
        )
        val tool = Tool(
            name = "search_web",
            description = "d".repeat(400),
            parameters = {
                InputSchema.Obj(
                    properties = buildJsonObject {
                        putJsonObject("query") { put("type", "string") }
                    },
                    required = listOf("query"),
                )
            },
            execute = { emptyList() },
        )
        val raw = estimateMessageTokensRaw(history) + estimateToolDefinitionTokensRaw(listOf(tool))
        // 4000 chars history + framing, image and document allowances, tool definition.
        assertTrue(raw > 1_000L + 1_024L + 4_096L)
        // Margin is applied on top of chars/4, and reserved output is added.
        assertEquals(1_250, estimateInputTokensWithMargin(1_000L))
        assertEquals(1_250 + 1_024, requiredContextTokens(1_000L, DEFAULT_RESERVED_OUTPUT_TOKENS))
        assertTrue(requiredContextTokens(raw, DEFAULT_RESERVED_OUTPUT_TOKENS) > raw)
    }

    @Test
    fun needsToolsReflectsMemorySearchAndSkills() {
        fun needs(
            memory: Boolean = false,
            search: Boolean = false,
            local: Int = 0,
            recent: Boolean = false,
            workspace: Boolean = false,
            skills: Int = 0,
            mcp: Int = 0,
        ) = chatTurnNeedsTools(memory, search, local, recent, workspace, skills, mcp)

        assertFalse(needs())
        assertTrue(needs(memory = true))
        assertTrue(needs(search = true))
        assertTrue(needs(skills = 1))
        assertTrue(needs(local = 1))
        assertTrue(needs(recent = true))
        assertTrue(needs(workspace = true))
        assertTrue(needs(mcp = 1))
        // Tool allowance grows with each active source instead of costing zero.
        val none = estimatedToolAndInjectionAllowanceTokens(false, false, 0, false, false, 0, 0, 0)
        val memoryAndSkills =
            estimatedToolAndInjectionAllowanceTokens(true, false, 0, false, false, 2, 0, 0)
        assertEquals(0L, none)
        assertTrue(memoryAndSkills > 0L)
    }

    @Test
    fun chatRankingBlocksUnknownAndTooSmallContextForProvenMinimum() {
        val mFits = Model(
            modelId = "meta-llama/llama-3.3-70b-instruct",
            displayName = "Fits 128k",
            chatSupported = true,
            contextLength = 131_072,
            abilities = listOf(ModelAbility.TOOL),
        )
        val mSmall = Model(
            modelId = "meta-llama/llama-3.3-70b-instruct",
            displayName = "Small 8k",
            chatSupported = true,
            contextLength = 8_192,
            abilities = listOf(ModelAbility.TOOL),
        )
        val mUnknown = Model(
            modelId = "meta-llama/llama-3.3-70b-instruct",
            displayName = "Unknown ctx",
            chatSupported = true,
            contextLength = null,
            abilities = listOf(ModelAbility.TOOL),
        )
        val (settings, _) = chatSettings(listOf(mFits, mSmall, mUnknown))

        // A long history whose estimated input + margin + reserved output
        // exceeds 8k: only the route with a proven fitting window may rank.
        val history = listOf(UIMessage.user("x".repeat(40_000)))
        val minContext = requiredContextTokens(
            estimateMessageTokensRaw(history),
            DEFAULT_RESERVED_OUTPUT_TOKENS,
        )
        assertTrue(minContext > 8_192)
        val decision = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "resuma",
                messages = history,
                requireTools = true,
                minContextTokens = minContext,
                now = now,
                explorationRoll = 0.9,
            ),
        )
        assertEquals(listOf(mFits.id), decision.routes.map { it.model.id })
        val reasons = decision.blocked.associate { it.model.id to it.reason }
        assertEquals(RouteBlockReason.INSUFFICIENT_CONTEXT, reasons[mSmall.id])
        // Unknown is unknown: never infinite, never an invented size.
        assertEquals(RouteBlockReason.UNKNOWN_CONTEXT_FOR_REQUIREMENT, reasons[mUnknown.id])
    }

    @Test
    fun compressionRanksWithRealContextNotSimpleWithoutContext() {
        val mFits = Model(
            modelId = "deepseek/deepseek-r1",
            displayName = "Fits 128k",
            chatSupported = true,
            contextLength = 131_072,
            abilities = listOf(ModelAbility.TOOL),
        )
        val mSmall = Model(
            modelId = "deepseek/deepseek-r1",
            displayName = "Small 8k",
            chatSupported = true,
            contextLength = 8_192,
            abilities = listOf(ModelAbility.TOOL),
        )
        val mUnknown = Model(
            modelId = "deepseek/deepseek-r1",
            displayName = "Unknown ctx",
            chatSupported = true,
            contextLength = null,
            abilities = listOf(ModelAbility.TOOL),
        )
        val (settings, _) = chatSettings(listOf(mFits, mSmall, mUnknown))

        // The real request to compress: system prompt + long history.
        val requestMessages = listOf(
            UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text("s".repeat(2_000)))),
            UIMessage.user("x".repeat(40_000)),
        )
        val required = compressionRequiredContextTokens(
            requestMessages = requestMessages,
            compressPrompt = "Resuma a conversa acima.",
            tools = emptyList(),
        )
        assertTrue(required > 8_192)
        // Even a tiny compression reserves summary output on top of the input.
        assertTrue(
            compressionRequiredContextTokens(listOf(UIMessage.user("oi")), "resuma", emptyList()) >
                COMPRESSION_RESERVED_OUTPUT_TOKENS,
        )

        val decision = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "",
                messages = requestMessages,
                requireTools = false,
                minContextTokens = required,
                now = now,
                explorationRoll = 0.9,
            ),
        )
        // Long real context is COMPLEX, never SIMPLE-without-context.
        assertEquals(ChatRequestComplexity.COMPLEX, decision.complexity)
        assertEquals(listOf(mFits.id), decision.routes.map { it.model.id })
        val reasons = decision.blocked.associate { it.model.id to it.reason }
        assertEquals(RouteBlockReason.INSUFFICIENT_CONTEXT, reasons[mSmall.id])
        assertEquals(RouteBlockReason.UNKNOWN_CONTEXT_FOR_REQUIREMENT, reasons[mUnknown.id])
    }

    @Test
    fun unknownOnlyPoolServesSmallRequestRankedBelowKnown() {
        val mKnown = Model(
            modelId = "meta-llama/llama-3.3-70b-instruct",
            displayName = "Known 128k",
            chatSupported = true,
            contextLength = 131_072,
            abilities = listOf(ModelAbility.TOOL),
        )
        val mUnknown = Model(
            modelId = "nvidia/llama-3.3-nemotron-super-49b-v1",
            displayName = "Unknown ctx",
            chatSupported = true,
            contextLength = null,
            abilities = listOf(ModelAbility.TOOL),
        )
        val (settings, _) = chatSettings(listOf(mUnknown, mKnown))
        val small = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "oi",
                messages = listOf(UIMessage.user("oi")),
                minContextTokens = UNKNOWN_CONTEXT_SMALL_REQUEST_MAX_TOKENS,
                now = now,
                explorationRoll = 0.9,
            ),
        )
        // Known-that-fits always outranks unknown, whatever the score.
        assertEquals(listOf(mKnown.id, mUnknown.id), small.routes.map { it.model.id })
        assertEquals(2, small.routes.last().contextTier)

        // Pool with ONLY unknown-context routes: a small AUTO request works.
        val (unknownOnly, _) = chatSettings(listOf(mUnknown))
        val decision = unknownOnly.rankChatRoutes(
            ChatRankingRequest(
                task = "oi",
                messages = listOf(UIMessage.user("oi")),
                minContextTokens = 2_048,
                now = now,
                explorationRoll = 0.9,
            ),
        )
        assertEquals(listOf(mUnknown.id), decision.routes.map { it.model.id })
    }

    @Test
    fun unknownOnlyPoolLargeRequestFallsToLabelledLastResort() {
        val mUnknown = Model(
            modelId = "nvidia/llama-3.3-nemotron-super-49b-v1",
            displayName = "Unknown ctx",
            chatSupported = true,
            contextLength = null,
            abilities = listOf(ModelAbility.TOOL),
        )
        val (settings, _) = chatSettings(listOf(mUnknown))
        val decision = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "resuma",
                messages = listOf(UIMessage.user("x".repeat(40_000))),
                minContextTokens = 20_000,
                now = now,
                explorationRoll = 0.9,
            ),
        )
        // Not an empty pool / dry error: best unknown runs, visibly labelled.
        assertEquals(listOf(mUnknown.id), decision.routes.map { it.model.id })
        assertEquals(3, decision.routes.single().contextTier)
        assertEquals(
            AutoSelectionReason.UNKNOWN_CONTEXT_LAST_RESORT,
            decision.selected!!.reason,
        )
        assertTrue(
            AutoSelectionReason.UNKNOWN_CONTEXT_LAST_RESORT.shortFallbackLabel()
                .contains("Contexto desconhecido"),
        )
    }

    @Test
    fun priorFillsNullContextMarkedAndNeverProvesProgramming() {
        // Catalog omits context; registry/models.dev prior fills it, marked.
        val fresh = Model(modelId = "deepseek-v4-flash", displayName = "DS V4 Flash", chatSupported = true)
        val (filled, isPrior) = mergedContextLength(fresh, old = null)
        assertTrue(filled != null && filled > PROGRAMMING_MIN_CONTEXT_TOKENS)
        assertTrue(isPrior)
        // Catalog value is proof and wins unmarked.
        val (catalog, catalogPrior) = mergedContextLength(fresh.copy(contextLength = 131_072), old = null)
        assertEquals(131_072, catalog)
        assertFalse(catalogPrior)
        // Merge omission does not erase a stored prior.
        val stored = fresh.copy(contextLength = 1_000_000, contextLengthIsPrior = true)
        val unknownFresh = Model(modelId = "totally-unknown-model-xyz", chatSupported = true)
        val (kept, keptPrior) = mergedContextLength(unknownFresh, old = stored)
        assertEquals(1_000_000, kept)
        assertTrue(keptPrior)
        // Prior ranks chat (tier 1) but is not Programming 32k proof.
        val priorModel = stored.copy(abilities = listOf(ModelAbility.TOOL))
        assertEquals(1, contextEvidenceTier(priorModel, 20_000))
        val provider = ProviderSetting.OpenAI(
            name = "PriorAPI", baseUrl = "https://prior.test/v1", apiKey = "fake", models = listOf(priorModel),
        )
        assertFalse(isProgrammingRouteAllowed(provider, priorModel))
        assertTrue(isProgrammingRouteAllowed(provider, priorModel.copy(contextLengthIsPrior = false)))
    }

    @Test
    fun documentAndOcrEstimateFromRealFileSize() {
        val doc = java.io.File.createTempFile("ctx-doc", ".txt")
        val img = java.io.File.createTempFile("ctx-img", ".png")
        try {
            doc.writeText("a".repeat(80_000))
            img.writeBytes(ByteArray(200_000))
            // Whole document text is inlined: ~80k chars / 4, not flat 4k.
            assertTrue(documentAttachmentTokens(doc.toURI().toString(), "text/plain") >= 20_000L)
            // Binary/archive is summarized, not inlined: flat allowance.
            assertEquals(4_096L, documentAttachmentTokens(doc.toURI().toString(), "application/zip"))
            // OCR allowance scales with image size but is capped.
            assertEquals(8_192L, imageAttachmentTokens(img.toURI().toString()))
            // Missing file falls back to the flat allowances.
            assertEquals(4_096L, documentAttachmentTokens("file:///nope/missing.txt", "text/plain"))
            assertEquals(1_024L, imageAttachmentTokens("file:///nope/missing.png"))
            val history = listOf(
                UIMessage(
                    role = MessageRole.USER,
                    parts = listOf(
                        UIMessagePart.Document(url = doc.toURI().toString(), fileName = "doc.txt", mime = "text/plain"),
                    ),
                ),
            )
            assertTrue(estimateMessageTokensRaw(history) >= 20_000L)
        } finally {
            doc.delete(); img.delete()
        }
    }

    @Test
    fun injectionAndToolSystemPromptMeasuredFromRealContent() {
        val flat = estimatedToolAndInjectionAllowanceTokens(false, false, 0, false, false, 0, 0, 1)
        val real = estimatedToolAndInjectionAllowanceTokens(
            false, false, 0, false, false, 0, 0, 1,
            promptInjectionContentChars = 40_000L,
        )
        assertTrue(real >= 10_000L && real > flat)
        val skillTool = Tool(
            name = "skill",
            description = "d",
            systemPrompt = { _, _ -> "s".repeat(8_000) },
            execute = { emptyList() },
        )
        assertTrue(
            estimateToolSystemPromptTokensRaw(
                listOf(skillTool),
                Model(modelId = "m"),
                listOf(UIMessage.user("oi")),
            ) >= 2_000L,
        )
    }

    @Test
    fun agentRequiredContextRefiltersRankedPool() {
        val provider = ProviderSetting.OpenAI(
            name = "CtxAPI", baseUrl = "https://ctx.test/v1", apiKey = "fake",
        )
        fun route(model: Model, tier: Int = 0) =
            FreeRoute(provider = provider, model = model, credentialId = "c", contextTier = tier)
        val small = route(Model(modelId = "small", contextLength = 16_384))
        val big = route(Model(modelId = "big", contextLength = 131_072))
        val unknown = route(Model(modelId = "unknown", contextLength = null), tier = 2)
        val prior = route(
            Model(modelId = "prior", contextLength = 65_536, contextLengthIsPrior = true), tier = 1,
        )
        // Grown requirement (real tools) drops catalog-too-small and unknown.
        val grown = filterChatRoutesForRequiredContext(listOf(small, unknown, prior, big), 40_000)
        assertEquals(listOf(big.model.id, prior.model.id), grown.map { it.model.id })
        // Small requirement keeps unknown, ranked below known and prior.
        val smallReq = filterChatRoutesForRequiredContext(listOf(unknown, prior, big), 4_096)
        assertEquals(listOf(big.model.id, prior.model.id, unknown.model.id), smallReq.map { it.model.id })
        // Tier-3 last resort survives any requirement.
        val lastResort = route(Model(modelId = "last", contextLength = null), tier = 3)
        assertEquals(
            listOf(lastResort.model.id),
            filterChatRoutesForRequiredContext(listOf(lastResort), 200_000).map { it.model.id },
        )
    }

    @Test
    fun auxiliaryRouteRanksWithEstimatedInputContext() {
        val mUnknown = Model(
            modelId = "meta-llama/llama-3.3-70b-instruct", displayName = "Unknown",
            chatSupported = true, contextLength = null, abilities = listOf(ModelAbility.TOOL),
        )
        val mBig = Model(
            modelId = "meta-llama/llama-3.3-70b-instruct", displayName = "Big 128k",
            chatSupported = true, contextLength = 131_072, abilities = listOf(ModelAbility.TOOL),
        )
        val (settings, _) = chatSettings(listOf(mUnknown, mBig))
        // Large auxiliary input: unknown preferred is skipped for known-big.
        val large = settings.resolveAuxiliaryRoute(mUnknown.id, minContextTokens = 40_000)
        assertEquals(mBig.id, large!!.second.id)
        // Small auxiliary input: unknown preferred may serve.
        val small = settings.resolveAuxiliaryRoute(mUnknown.id, minContextTokens = 2_048)
        assertEquals(mUnknown.id, small!!.second.id)
    }

    @Test
    fun chatFailoverAfterProvenContextFailureNeverTriesSmallerWindow() = runBlocking {
        fun route(name: String, baseUrl: String, model: Model) = FreeRoute(
            provider = ProviderSetting.OpenAI(
                name = name, baseUrl = baseUrl, apiKey = "fake", models = listOf(model),
            ),
            model = model,
            toolsVerified = true,
            credentialId = "cred-$name-${model.modelId}",
            selectionReason = AutoSelectionReason.BEST_AVAILABLE,
        )
        val primary = Model(
            modelId = "primary", chatSupported = true,
            contextLength = 131_072, abilities = listOf(ModelAbility.TOOL),
        )
        val equal = Model(
            modelId = "equal", chatSupported = true,
            contextLength = 131_072, abilities = listOf(ModelAbility.TOOL),
        )
        val smaller = Model(
            modelId = "smaller", chatSupported = true,
            contextLength = 65_536, abilities = listOf(ModelAbility.TOOL),
        )
        val pMain = ProviderSetting.OpenAI(
            name = "Main", baseUrl = "https://main.test/v1", apiKey = "fake",
            models = listOf(primary, equal),
        )
        val routes = listOf(
            FreeRoute(pMain, primary, toolsVerified = true, credentialId = "c1",
                selectionReason = AutoSelectionReason.BEST_AVAILABLE),
            route("Other", "https://other.test/v1", smaller),
            FreeRoute(pMain, equal, toolsVerified = true, credentialId = "c2",
                selectionReason = AutoSelectionReason.BEST_AVAILABLE),
        )
        val called = mutableListOf<String>()
        val router = FreeRoutingProvider(
            resolve = { setting ->
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) =
                        emptyList<Model>()
                    override suspend fun generateText(
                        providerSetting: ProviderSetting,
                        messages: List<UIMessage>,
                        params: TextGenerationParams,
                    ) = error("unused")
                    override suspend fun streamText(
                        providerSetting: ProviderSetting,
                        messages: List<UIMessage>,
                        params: TextGenerationParams,
                    ) = flow {
                        called += params.model.modelId
                        if (params.model.modelId == "primary") throw ProviderHttpException(413)
                        emit(StreamChunk.TextDelta("t", "ok"))
                        emit(StreamChunk.Finish(finishReason = "stop"))
                    }
                }
            },
            candidates = routes,
            status = MutableStateFlow(null),
            requiredContextTokens = 40_000,
        )
        val chunks = router.streamText(
            routes.first().provider,
            listOf(UIMessage.user("x".repeat(40_000))),
            TextGenerationParams(model = primary),
        ).toList()
        assertEquals("ok", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        // Diversification alone would pick the smaller other-provider route;
        // the proven-context floor excludes it.
        assertEquals(listOf("primary", "equal"), called)
    }
}
