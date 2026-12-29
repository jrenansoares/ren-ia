package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.normalized
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelPricing
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Correção mínima pós-auditoria final: R1 (pool vazio no Automático nunca
 * roda direto fora da política), item 12 (rótulo de custo reflete o custo
 * real), R5 (aviso de custo manual) e resíduo legado (ack de um modelo
 * não vira confiança USER do provedor inteiro).
 */
class PosAuditoriaFinalTest {
    private val now = 1_000_000L

    private fun model(id: String, pricing: ModelPricing? = null) = Model(
        modelId = id,
        displayName = id,
        chatSupported = true,
        contextLength = 65_536,
        maxOutputTokens = 8_192,
        pricing = pricing,
    )

    private fun provider(models: List<Model>, baseUrl: String = "https://api.groq.com/openai/v1") =
        ProviderSetting.OpenAI(
            name = "Groq",
            baseUrl = baseUrl,
            apiKey = "key-1",
            enabled = true,
            models = models,
        )

    private fun automaticSettings(provider: ProviderSetting) = Settings(
        providers = listOf(provider),
        freeRouter = FreeRouterSettings(
            enabled = true,
            automaticManagement = true,
            selectionMode = ModelSelectionMode.AUTO,
        ),
    )

    /** The factory's empty-pool decision, composed exactly as it wires it. */
    private fun emptyPoolMayProceed(
        settings: Settings,
        provider: ProviderSetting,
        model: Model,
        mode: ModelSelectionMode = ModelSelectionMode.AUTO,
    ): Boolean = settings.automaticChatTurnMayProceed(
        selectionMode = mode,
        automaticPoolEmpty = true,
        manualFallbackAvailable = settings.isManualFallbackAllowed(
            provider,
            provider.resolvedCredentials().single().credentialId,
            model,
        ),
    )

    // ---- R1: Automático + pool vazio ----

    @Test
    fun automaticEmptyPoolPaidManualModelDoesNotRun() {
        val paid = model("paid-model", ModelPricing(prompt = "0.001", completion = "0.002"))
        val provider = provider(listOf(paid))
        // Nem com confiança do usuário: preço pago nunca entra no Automático.
        val settings = automaticSettings(provider).withProviderTrust(provider, chat = true, now = now)
        assertFalse(emptyPoolMayProceed(settings, provider, paid))
        assertFalse(
            emptyPoolMayProceed(settings, provider, paid, ModelSelectionMode.PREFERRED),
        )
    }

    @Test
    fun automaticEmptyPoolUnknownWithoutUserTrustDoesNotRun() {
        val unknown = model("unknown-model")
        val provider = provider(listOf(unknown))

        val untrusted = automaticSettings(provider)
        assertFalse(emptyPoolMayProceed(untrusted, provider, unknown))

        // Confiança só de migração não autoriza custo desconhecido.
        val migrationTrusted = untrusted.withProviderTrust(
            provider, chat = true, source = ProviderTrustSource.MIGRATION, now = now,
        )
        assertFalse(emptyPoolMayProceed(migrationTrusted, provider, unknown))

        // Excluído pelo usuário não volta nem com confiança vigente.
        val excluded = untrusted.withProviderTrust(provider, chat = true, now = now).let {
            it.copy(freeRouter = it.freeRouter.copy(excludedModelIds = listOf(unknown.id)))
        }
        assertFalse(emptyPoolMayProceed(excluded, provider, unknown))
    }

    @Test
    fun automaticEmptyPoolAllowedManualFallbackStillRuns() {
        val unknown = model("unknown-model")
        val provider = provider(listOf(unknown))
        val trusted = automaticSettings(provider).withProviderTrust(provider, chat = true, now = now)
        assertTrue(emptyPoolMayProceed(trusted, provider, unknown))

        // Gratuito confirmado roda sem confiança.
        val free = model("free-model:free", ModelPricing(prompt = "0", completion = "0"))
        val openRouter = provider(listOf(free), baseUrl = "https://openrouter.ai/api/v1")
        assertTrue(emptyPoolMayProceed(automaticSettings(openRouter), openRouter, free))
    }

    @Test
    fun explicitPinAndRouterOffStillRunManualModel() {
        val paid = model("paid-model", ModelPricing(prompt = "0.001", completion = "0.002"))
        val provider = provider(listOf(paid))
        val settings = automaticSettings(provider)
        // Pin explícito é escolha do usuário: continua rodando.
        assertTrue(emptyPoolMayProceed(settings, provider, paid, ModelSelectionMode.PINNED))
        // Roteador desligado é modo manual: idem.
        val manual = settings.copy(freeRouter = settings.freeRouter.copy(enabled = false))
        assertTrue(emptyPoolMayProceed(manual, provider, paid))
        // Pool não vazio segue pelo roteador normalmente.
        assertTrue(
            settings.automaticChatTurnMayProceed(
                selectionMode = ModelSelectionMode.AUTO,
                automaticPoolEmpty = false,
                manualFallbackAvailable = false,
            ),
        )
    }

    // ---- Item 12: rótulo de custo ----

    @Test
    fun costLabelReflectsRealCostNotJustTrust() {
        val paid = model("paid-model", ModelPricing(prompt = "0.001", completion = "0"))
        val unknown = model("unknown-model")
        val provider = provider(listOf(paid, unknown))
        val userTrusted = automaticSettings(provider).withProviderTrust(provider, chat = true, now = now)
        // Pago continua pago mesmo com provedor confiável.
        assertEquals(ModelCostLabel.PAID, userTrusted.modelCostLabel(provider, paid))
        assertEquals(ModelCostLabel.PROVIDER_TRUSTED, userTrusted.modelCostLabel(provider, unknown))

        val migrationTrusted = automaticSettings(provider).withProviderTrust(
            provider, chat = true, source = ProviderTrustSource.MIGRATION, now = now,
        )
        // Desconhecido sem confiança do usuário é desconhecido, não confiável.
        assertEquals(ModelCostLabel.UNKNOWN, migrationTrusted.modelCostLabel(provider, unknown))
        assertEquals(ModelCostLabel.PAID, migrationTrusted.modelCostLabel(provider, paid))

        // Preço legível não positivo: confiança (mesmo de migração) autoriza.
        val zeroCustom = model("zero-model", ModelPricing(prompt = "0", completion = "0"))
        val custom = provider(listOf(zeroCustom), baseUrl = "https://example.test/v1")
        val customMigration = automaticSettings(custom).withProviderTrust(
            custom, chat = true, source = ProviderTrustSource.MIGRATION, now = now,
        )
        assertEquals(ModelCostLabel.PROVIDER_TRUSTED, customMigration.modelCostLabel(custom, zeroCustom))
        assertEquals(ModelCostLabel.UNKNOWN, automaticSettings(custom).modelCostLabel(custom, zeroCustom))

        // Gratuito confirmado vence o rótulo de confiança.
        val free = model("free-model:free", ModelPricing(prompt = "0", completion = "0"))
        val openRouter = provider(listOf(free), baseUrl = "https://openrouter.ai/api/v1")
        assertEquals(
            ModelCostLabel.CONFIRMED_FREE,
            automaticSettings(openRouter).modelCostLabel(openRouter, free),
        )
    }

    // ---- R5: aviso de custo ao selecionar modelo manual ----

    @Test
    fun manualCostWarningMatchesTrustAndPrice() {
        val unknown = model("unknown-model")
        val paid = model("paid-model", ModelPricing(prompt = "0.001", completion = "0"))
        val provider = provider(listOf(unknown, paid))

        val userTrusted = automaticSettings(provider).withProviderTrust(provider, chat = true, now = now)
        // Pricing null com confiança do usuário: sem aviso dizendo que não há confiança.
        assertFalse(userTrusted.needsManualCostWarning(provider, unknown))
        // Pago avisa mesmo com confiança: nunca entra no Automático.
        assertTrue(userTrusted.needsManualCostWarning(provider, paid))

        val migrationTrusted = automaticSettings(provider).withProviderTrust(
            provider, chat = true, source = ProviderTrustSource.MIGRATION, now = now,
        )
        assertTrue(migrationTrusted.needsManualCostWarning(provider, unknown))
        assertTrue(automaticSettings(provider).needsManualCostWarning(provider, unknown))

        val free = model("free-model:free", ModelPricing(prompt = "0", completion = "0"))
        val openRouter = provider(listOf(free), baseUrl = "https://openrouter.ai/api/v1")
        assertFalse(automaticSettings(openRouter).needsManualCostWarning(openRouter, free))
    }

    // ---- Resíduo legado: ack de um modelo não escala ----

    @Test
    fun legacySingleModelAckDoesNotBecomeUserProviderTrust() {
        val unknown = model("unknown-model")
        val provider = provider(listOf(unknown))
        val migrated = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(
                costAcknowledgements = listOf(
                    ModelCostAcknowledgement(
                        provider.id, unknown.id, legacyModelCheckFingerprint(provider, unknown),
                    ),
                ),
            ),
        ).normalized()

        assertTrue(migrated.freeRouter.costAcknowledgements.isEmpty())
        // Nunca confiança USER do provedor inteiro p/ preço desconhecido.
        assertFalse(migrated.hasUserChatTrust(provider))
        val credentialId = provider.resolvedCredentials().single().credentialId
        assertFalse(migrated.isChatTrustSufficientForModel(provider, credentialId, unknown))
        assertFalse(migrated.isManualFallbackAllowed(provider, credentialId, unknown))
        assertFalse(migrated.hasProgrammingTrust(provider))
    }

    @Test
    fun legacyBroadAuthorizationDoesNotBecomeUserTrustEither() {
        val unknown = model("unknown-model")
        val provider = provider(listOf(unknown))
        val migrated = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(
                providerAuthorizations = listOf(
                    ProviderRoutingAuthorization(
                        provider.id, legacyProviderConnectionFingerprint(provider),
                    ),
                ),
            ),
        ).normalized()

        assertTrue(migrated.freeRouter.providerAuthorizations.isEmpty())
        assertFalse(migrated.hasUserChatTrust(provider))
        val credentialId = provider.resolvedCredentials().single().credentialId
        assertFalse(migrated.isChatTrustSufficientForModel(provider, credentialId, unknown))
        assertFalse(migrated.hasProgrammingTrust(provider))
    }
}
