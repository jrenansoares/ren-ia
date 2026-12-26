package br.com.projetoia.app.data.ai

import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelPricing
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import br.com.projetoia.app.data.ai.tools.resolveWorkspaceToolApproval
import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.model.Assistant
import br.com.projetoia.app.data.model.Conversation
import br.com.projetoia.app.data.model.ConversationConfig
import br.com.projetoia.app.data.model.getAssistantOf
import br.com.projetoia.app.data.model.withAssistantUpdate
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ProgrammingModeTest {
    private val free = Model(
        // Evidenced coder family: a generic qwen*coder name no longer clears
        // the programming quality floor on name pattern alone.
        modelId = "qwen/qwen3-coder:free", chatSupported = true, abilities = listOf(ModelAbility.TOOL),
        contextLength = 131_072, maxOutputTokens = 8_192, pricing = ModelPricing(prompt = "0", completion = "0"),
    )
    private val provider = ProviderSetting.OpenAI(baseUrl = "https://openrouter.ai/api/v1", apiKey = "fake-test-key", models = listOf(free))

    @Test fun onlyKnownContextNonAliasRoutesPass() {
        assertTrue(isProgrammingRouteAllowed(provider, free))
        // Opaque aliases and Pollinations never enter Programming.
        assertFalse(isProgrammingRouteAllowed(provider, free.copy(modelId = "openrouter/free")))
        val pollinations = ProviderSetting.OpenAI(
            baseUrl = "https://text.pollinations.ai/openai/v1", apiKey = "", models = listOf(free),
        )
        assertFalse(isProgrammingRouteAllowed(pollinations, free.copy(modelId = "openai-fast")))
        // Unknown or too-small context never passes.
        assertFalse(isProgrammingRouteAllowed(provider, free.copy(contextLength = null)))
        assertFalse(isProgrammingRouteAllowed(provider, free.copy(contextLength = 8192)))
        // Positive price blocks even with a free-sounding name.
        assertFalse(isProgrammingRouteAllowed(provider, free.copy(pricing = ModelPricing(prompt = "0.1", completion = "0"))))
        // The real synthetic tool call, not catalog metadata, gates programming eligibility.
        assertTrue(isProgrammingRouteAllowed(provider, free.copy(abilities = emptyList())))
        assertFalse(isProgrammingRouteAllowed(provider.copy(apiKey = ""), free))
        assertFalse(isProgrammingRouteAllowed(provider.copy(enabled = false), free))
        assertFalse(isProgrammingRouteAllowed(provider.copy(useResponseApi = true), free))
        assertFalse(isProgrammingRouteAllowed(provider.copy(chatCompletionsPath = "/other"), free))
    }

    @Test fun customEndpointsNeedExplicitVerificationAndCostConsent() {
        for (url in listOf("https://other.test/v1", "https://api.groq.com/openai/v1")) {
            val custom = provider.copy(baseUrl = url)
            val settings = Settings(
                providers = listOf(custom),
                freeRouter = FreeRouterSettings(approvedModelIds = listOf(free.id)),
            )
            assertTrue(settings.programmingRoutes().isEmpty())
        }
    }

    @Test fun explicitApprovalsStillMatterWhenTheGlobalRouterIsOff() {
        val now = System.currentTimeMillis()
        val paid = free.copy(id = Uuid.random(), modelId = "qwen/paid")
        val p = provider.copy(models = listOf(free, paid))
        val unapproved = Settings(providers = listOf(p))
        assertTrue(unapproved.programmingRoutes(now = now).isEmpty())
        val approved = unapproved.copy(freeRouter = FreeRouterSettings(enabled = false, approvedModelIds = listOf(free.id, paid.id)))
            .recordModelCheck(
                ModelCheck(
                    p.id, free.id, modelCheckFingerprint(p, free), now, 1L, ModelCheckStatus.OK,
                    toolsVerified = true, toolLevel = ToolCapabilityLevel.AGENT, toolVerifiedAt = now,
                ),
            )
        // Zero price alone is not Programming consent.
        assertTrue(approved.programmingRoutes(now = now).isEmpty())
        val consented = approved.grantConsent(p, listOf(free), setOf(ConsentScope.PROGRAMMING))
        assertEquals(listOf(free.id), consented.programmingRoutes(now = now).map { it.model.id })
    }

    @Test fun explicitlyConsentedModelsKeepCostConsentAndVerifiedToolSupport() {
        val now = System.currentTimeMillis()
        val paid = Model(modelId = "llama-3.3-70b-versatile", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val groq = ProviderSetting.OpenAI(
            baseUrl = "https://api.groq.com/openai/v1",
            apiKey = "fake-test-key",
            models = listOf(paid),
        )
        val initial = Settings(
            providers = listOf(groq),
            freeRouter = FreeRouterSettings(approvedModelIds = listOf(paid.id)),
        ).grantConsent(groq, listOf(paid), setOf(ConsentScope.PROBE, ConsentScope.CHAT))
        val check = ModelCheck(
            providerId = groq.id,
            modelId = paid.id,
            fingerprint = modelCheckFingerprint(groq, paid),
            checkedAt = now,
            durationMs = 1L,
            status = ModelCheckStatus.OK,
            toolsVerified = true,
            toolLevel = ToolCapabilityLevel.AGENT,
            toolVerifiedAt = now,
        )

        val consented = initial.recordModelCheck(check)
        val updatedProvider = consented.providers.single()
        val updatedModel = updatedProvider.models.single()
        assertTrue(ModelAbility.TOOL in updatedModel.abilities)
        assertTrue(consented.hasCostAcknowledged(updatedProvider, updatedModel))
        // Chat consent does not cover sending project code.
        assertTrue(consented.programmingRoutes(now = now).isEmpty())
        val programmingConsented = consented.grantConsent(groq, listOf(updatedModel), setOf(ConsentScope.PROGRAMMING))
        assertEquals(listOf(paid.id), programmingConsented.programmingRoutes(now = now).map { it.model.id })
        val withoutConsent = initial.copy(freeRouter = initial.freeRouter.copy(routeConsents = emptyList())).recordModelCheck(check)
        assertTrue(withoutConsent.programmingRoutes(now = now).isEmpty())
    }

    @Test fun startingAndLeavingTheModeOnlyChangeTheCurrentConversation() {
        val assistant = Assistant(chatModelId = free.id)
        val settings = Settings(assistants = listOf(assistant), assistantId = assistant.id, providers = listOf(provider))
        val draft = Conversation(assistantId = assistant.id, messageNodes = emptyList())
        val project = Uuid.random()
        val active = draft.withProgrammingProject(settings, project)
        assertTrue(active.config!!.programmingMode)
        assertEquals(project, settings.getAssistantOf(active).workspaceId)
        assertNull(settings.assistants.single().workspaceId)
        assertNull(draft.config)
        val resumed = Json.decodeFromString<Conversation>(Json.encodeToString(active))
        assertEquals(active.config, resumed.config)
        val changed = resumed.withAssistantUpdate(settings.getAssistantOf(resumed).copy(temperature = 0.2f), settings)
        assertTrue(changed.config!!.programmingMode)
        val inactive = changed.withProgrammingProject(settings, null)
        assertFalse(inactive.config!!.programmingMode)
        assertNull(inactive.config.workspaceId)
        assertEquals(active.messageNodes, inactive.messageNodes)
    }

    @Test fun changingTheProjectClearsItsOldWorkingDirectory() {
        val assistant = Assistant(chatModelId = free.id)
        val settings = Settings(assistants = listOf(assistant), assistantId = assistant.id, providers = listOf(provider))
        val a = Uuid.random()
        val active = Conversation(assistantId = assistant.id, messageNodes = emptyList()).withProgrammingProject(settings, a).copy(workspaceCwd = "/workspace/old")
        assertEquals("/workspace/old", active.withProgrammingProject(settings, a).workspaceCwd)
        assertNull(active.withProgrammingProject(settings, Uuid.random()).workspaceCwd)
        assertNull(active.withProgrammingProject(settings, null).workspaceCwd)
    }

    @Test fun oldConversationConfigsDoNotEnableProgramming() {
        assertFalse(Json.decodeFromString<ConversationConfig>("{}").programmingMode)
    }

    @Test fun legacyProjectOverridesCannotSilentlyApproveProgrammingActions() {
        val overrides = mapOf("workspace_shell" to false, "workspace_write_file" to false, "workspace_edit_file" to false)
        for (name in overrides.keys) assertTrue(resolveWorkspaceToolApproval(name, overrides, forceApprovals = true))
        assertFalse(resolveWorkspaceToolApproval("workspace_read_file", overrides, forceApprovals = true))
        assertFalse(resolveWorkspaceToolApproval("workspace_shell", overrides))
    }

    @Test fun theDispatchBoundaryNeverCallsPaidOrUnknownRoutes() = runBlocking {
        val now = System.currentTimeMillis()
        val paid = free.copy(id = Uuid.random(), modelId = "vendor/paid")
        var calls = 0
        val fake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = error("unused")
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow<StreamChunk> {
                assertTrue(isProgrammingRouteAllowed(providerSetting, params.model))
                calls++
                emit(StreamChunk.TextDelta("text", "ok"))
            }
        }
        val router = FreeRoutingProvider(
            resolve = { fake },
            candidates = Settings(
                providers = listOf(provider.copy(models = listOf(free, paid))),
                freeRouter = FreeRouterSettings(approvedModelIds = listOf(free.id, paid.id)),
            ).grantConsent(provider, listOf(free), setOf(ConsentScope.PROGRAMMING))
                .recordModelCheck(
                    ModelCheck(
                        provider.id, free.id, modelCheckFingerprint(provider, free), now, 1L, ModelCheckStatus.OK,
                        toolsVerified = true, toolLevel = ToolCapabilityLevel.AGENT, toolVerifiedAt = now,
                    ),
                ).programmingRoutes(now = now),
            status = MutableStateFlow(null),
            allowed = ::isProgrammingRouteAllowed,
        )
        assertEquals(1, router.streamText(provider, emptyList(), TextGenerationParams(free)).toList().size)
        assertEquals(1, calls)
        assertEquals(free.id, router.activeModelId)
    }

    @Test fun pinnedProgrammingRoutesOnlyThePinnedModel() {
        val now = System.currentTimeMillis()
        val other = free.copy(id = Uuid.random(), modelId = "vendor/other:free")
        val p = provider.copy(models = listOf(free, other))
        var settings = Settings(
            providers = listOf(p),
            freeRouter = FreeRouterSettings(
                approvedModelIds = listOf(free.id, other.id),
                selectionMode = ModelSelectionMode.PINNED,
            ),
        ).grantConsent(p, listOf(free, other), setOf(ConsentScope.PROGRAMMING))
        settings = settings.recordModelCheck(
            ModelCheck(
                p.id, free.id, modelCheckFingerprint(p, free), now, 1L, ModelCheckStatus.OK,
                toolsVerified = true, toolLevel = ToolCapabilityLevel.AGENT, toolVerifiedAt = now,
            ),
        ).recordModelCheck(
            ModelCheck(
                p.id, other.id, modelCheckFingerprint(p, other), now, 1L, ModelCheckStatus.OK,
                toolsVerified = true, toolLevel = ToolCapabilityLevel.AGENT, toolVerifiedAt = now,
            ),
        )
        fun pinnedRoutes(s: Settings, selected: Uuid?) = s.rankProgrammingRoutes(
            ProgrammingRankingRequest(
                preferredModelId = selected,
                selectionMode = ModelSelectionMode.PINNED,
                now = now,
            ),
        ).routes
        assertEquals(listOf(free.id), pinnedRoutes(settings, free.id).map { it.model.id })
        // Pinned model without PROGRAMMING consent: empty, never the other model.
        val revoked = settings.revokeConsent(p, free, ConsentScope.PROGRAMMING)
        assertTrue(pinnedRoutes(revoked, free.id).isEmpty())
        assertTrue(pinnedRoutes(settings, null).isEmpty())
    }

    @Test fun auxiliaryAssistantSettingsAreNotInheritedByProgramming() {
        val original = Assistant(enableMemory = true, enableWebSearch = true, enableRecentChatsReference = true, customHeaders = listOf(CustomHeader("X-Test", "fake")))
        val restricted = original.forProgramming()
        assertFalse(restricted.enableMemory)
        assertFalse(restricted.enableWebSearch)
        assertFalse(restricted.enableRecentChatsReference)
        assertTrue(restricted.localTools.isEmpty())
        assertTrue(restricted.customHeaders.isEmpty())
        assertTrue(original.enableMemory)
    }
}
