package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.normalized
import br.com.projetoia.app.data.model.Assistant
import br.com.projetoia.app.data.model.Conversation
import br.com.projetoia.app.data.model.ConversationConfig
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelPricing
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Fatia B (vazamento/privacidade): achados 2, 5, 4, 11 do Antigravity.
 * Auxiliar (título/sugestões/tradução/memória) respeita o interruptor
 * sem-chave e modelos excluídos; Programação não vaza p/ provedor sem
 * confiança programming nem keyless; aviso de primeiro uso segura o
 * contato keyless; compressão não readmite janela desconhecida.
 */
class FatiaBPrivacidadeTest {
    private val now = 1_000_000L

    private fun starterModel() = Model(
        modelId = "openai-fast",
        displayName = "openai-fast",
        chatSupported = true,
        contextLength = 65_536,
        maxOutputTokens = 8_192,
        abilities = listOf(ModelAbility.TOOL),
    )

    private fun starter(models: List<Model>) = ProviderSetting.OpenAI(
        name = "Pollinations",
        baseUrl = "https://text.pollinations.ai/openai/v1",
        apiKey = "",
        enabled = true,
        models = models,
    )

    private fun groqModel(id: String = "llama-3.3-70b-versatile") = Model(
        modelId = id,
        displayName = id,
        chatSupported = true,
        contextLength = 131_072,
        maxOutputTokens = 8_192,
        abilities = listOf(ModelAbility.TOOL),
    )

    private fun groq(models: List<Model>) = ProviderSetting.OpenAI(
        name = "Groq",
        baseUrl = "https://api.groq.com/openai/v1",
        apiKey = "fake-test-key",
        enabled = true,
        models = models,
    )

    // ---- 1. Auxiliar respeita interruptor sem-chave e excluídos ----

    @Test
    fun auxiliaryNeverUsesStarterWhenKeylessSwitchOff() {
        val model = starterModel()
        val provider = starter(listOf(model))
        val settings = Settings(
            providers = listOf(provider),
            fastModelId = model.id,
            freeRouter = FreeRouterSettings(enabled = true, keylessStartersEnabled = false),
        )
        assertFalse(settings.isCostPolicyAllowed(provider, model))
        assertNull(settings.resolveAuxiliaryRoute(model.id, enforceFreePolicy = true))
        // Nem com a política de custo desligada (modelo rápido manual):
        // o interruptor sem-chave é do usuário, vale p/ todo auxiliar.
        assertNull(settings.resolveAuxiliaryRoute(model.id, enforceFreePolicy = false))
    }

    @Test
    fun auxiliaryFallsBackToTrustedRouteWhenStarterSwitchOff() {
        val starterModel = starterModel()
        val trusted = groqModel()
        val groqProvider = groq(listOf(trusted))
        val settings = Settings(
            providers = listOf(starter(listOf(starterModel)), groqProvider),
            fastModelId = starterModel.id,
            freeRouter = FreeRouterSettings(enabled = true, keylessStartersEnabled = false),
        ).withProviderTrust(groqProvider, chat = true)
        val resolved = settings.resolveAuxiliaryRoute(starterModel.id, enforceFreePolicy = true)
        assertEquals(trusted.id, resolved?.second?.id)
    }

    @Test
    fun auxiliaryNeverUsesExcludedModel() {
        val model = groqModel()
        val provider = groq(listOf(model))
        val settings = Settings(
            providers = listOf(provider),
            fastModelId = model.id,
            freeRouter = FreeRouterSettings(enabled = true, excludedModelIds = listOf(model.id)),
        ).withProviderTrust(provider, chat = true)
        assertFalse(settings.isCostPolicyAllowed(provider, model))
        assertNull(settings.resolveAuxiliaryRoute(model.id, enforceFreePolicy = true))
        assertNull(settings.resolveAuxiliaryRoute(model.id, enforceFreePolicy = false))
    }

    @Test
    fun consolidationRespectsKeylessSwitchAndExcludedWhenRouterOff() {
        val starterModel = starterModel()
        val settings = Settings(
            providers = listOf(starter(listOf(starterModel))),
            memoryModelId = starterModel.id,
            freeRouter = FreeRouterSettings(enabled = false, keylessStartersEnabled = false),
        )
        assertNull(settings.consolidationRoute(null, Assistant()))

        val excluded = groqModel()
        val excludedSettings = Settings(
            providers = listOf(groq(listOf(excluded))),
            memoryModelId = excluded.id,
            freeRouter = FreeRouterSettings(enabled = false, excludedModelIds = listOf(excluded.id)),
        )
        assertNull(excludedSettings.consolidationRoute(null, Assistant()))
    }

    // ---- 2. Guarda de Programação na função central ----

    @Test
    fun programmingAuxiliaryNeedsProgrammingTrustAndNeverKeyless() {
        val starterModel = starterModel()
        val chatOnly = groqModel()
        val groqProvider = groq(listOf(chatOnly))
        val chatTrusted = Settings(
            providers = listOf(starter(listOf(starterModel)), groqProvider),
            fastModelId = chatOnly.id,
            freeRouter = FreeRouterSettings(enabled = true, keylessStartersEnabled = true),
        ).withProviderTrust(groqProvider, chat = true)
        // Confiança de chat não basta e o starter keyless nunca entra.
        assertNull(
            chatTrusted.resolveAuxiliaryRoute(chatOnly.id, programmingMode = true),
        )
        assertNull(
            chatTrusted.resolveAuxiliaryRoute(starterModel.id, programmingMode = true),
        )

        val programmingTrusted = chatTrusted.withProviderTrust(groqProvider, programming = true)
        val resolved = programmingTrusted.resolveAuxiliaryRoute(chatOnly.id, programmingMode = true)
        assertEquals(chatOnly.id, resolved?.second?.id)
    }

    @Test
    fun consolidationNeverRunsForProgrammingConversation() {
        val model = groqModel()
        val provider = groq(listOf(model))
        val settings = Settings(
            providers = listOf(provider),
            memoryModelId = model.id,
            freeRouter = FreeRouterSettings(enabled = true),
        ).withProviderTrust(provider, chat = true, programming = true)
        val conversation = Conversation(
            assistantId = Uuid.random(),
            messageNodes = emptyList(),
            config = ConversationConfig(programmingMode = true),
        )
        assertNull(settings.consolidationRoute(conversation, Assistant()))
    }

    // ---- 3. Aviso de primeiro uso segura contato keyless ----

    @Test
    fun cleanInstallHoldsKeylessUntilNoticeDismissed() {
        val clean = Settings().normalized()
        assertEquals(false, clean.freeRouter.keylessNoticeDismissed)
        val starterProvider = clean.providers.first { isKeylessAnonymousProvider(it) }
        assertFalse(clean.keylessStartersAllowed(starterProvider))
        assertTrue(
            clean.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now))
                .eligible.none { isKeylessAnonymousProvider(it.provider) },
        )
        assertTrue(clean.providerProbeCandidates(starterProvider, force = true, now = now).isEmpty())

        val dismissed = clean.copy(
            freeRouter = clean.freeRouter.copy(keylessNoticeDismissed = true),
        )
        assertTrue(dismissed.keylessStartersAllowed(starterProvider))
    }

    @Test
    fun upgradeIsNotBlockedRetroactivelyByKeylessNotice() {
        // Já migrou numa versão anterior: já usa o app, não segura.
        val migrated = Settings(
            freeRouter = FreeRouterSettings(providerTrustMigrationDone = true),
        ).normalized()
        assertEquals(true, migrated.freeRouter.keylessNoticeDismissed)

        // Upgrade de versão antiga com provedor configurado: idem.
        val configured = Settings(
            providers = listOf(groq(listOf(groqModel()))),
        ).normalized()
        assertEquals(true, configured.freeRouter.keylessNoticeDismissed)
    }

    // ---- 5. Compressão sem lastResort de janela desconhecida ----

    @Test
    fun unknownContextLastResortCanBeOptedOutForCompression() {
        val unknown = Model(
            modelId = "qwen/qwen3-coder:free",
            displayName = "qwen3-coder",
            chatSupported = true,
            contextLength = null,
            maxOutputTokens = 8_192,
            pricing = ModelPricing(prompt = "0", completion = "0"),
            abilities = listOf(ModelAbility.TOOL),
        )
        val provider = ProviderSetting.OpenAI(
            name = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            apiKey = "fake-test-key",
            enabled = true,
            models = listOf(unknown),
        )
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(enabled = true),
        )
        // Chat comum mantém o último recurso visível (tier 3).
        val chat = settings.rankChatRoutes(
            ChatRankingRequest(minContextTokens = 40_000, now = now, explorationRoll = 1.0),
        )
        assertEquals(1, chat.routes.size)
        assertTrue(chat.routes.single().contextTier >= 3)

        // Compressão (histórico longo) não readmite janela desconhecida.
        val compression = settings.rankChatRoutes(
            ChatRankingRequest(
                minContextTokens = 40_000,
                now = now,
                explorationRoll = 1.0,
                allowUnknownContextLastResort = false,
            ),
        )
        assertTrue(compression.routes.isEmpty())
        assertTrue(
            settings.automaticRoutes(
                task = "",
                minContextTokens = 40_000,
                now = now,
                allowUnknownContextLastResort = false,
            ).isEmpty(),
        )
    }
}
