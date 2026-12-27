package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelPricing
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchReleasePlanTest {
    private fun model(id: String, pricing: ModelPricing? = null) = Model(
        modelId = id,
        displayName = id,
        chatSupported = true,
        contextLength = 65_536,
        pricing = pricing,
    )

    private fun openRouter(models: List<Model>) = ProviderSetting.OpenAI(
        name = "OpenRouter",
        baseUrl = "https://openrouter.ai/api/v1",
        apiKey = "test-key",
        enabled = true,
        models = models,
    )

    private fun unknownProvider(models: List<Model>) = ProviderSetting.OpenAI(
        name = "Groq",
        baseUrl = "https://api.groq.com/openai/v1",
        apiKey = "test-key",
        enabled = true,
        models = models,
    )

    private val zeroPrice = ModelPricing(prompt = "0", completion = "0")

    @Test
    fun emptyPoolShowsBannerWithConfirmedFreeAndUnknownItemizedSeparately() {
        val free = model("free-model:free", zeroPrice)
        val unknown = model("llama-3.3-70b-versatile")
        val paid = model("paid-model", ModelPricing(prompt = "0.001", completion = "0.002"))
        val settings = Settings(providers = listOf(openRouter(listOf(free, paid)), unknownProvider(listOf(unknown))))

        val plan = settings.batchReleasePlan(now = 1_000_000L)

        assertEquals(0, plan.eligibleRouteCount)
        assertTrue(plan.showBanner)
        assertEquals(listOf(free.id), plan.confirmedFree.map { it.model.id })
        assertEquals(listOf(unknown.id), plan.unknownCost.map { it.model.id })
        assertEquals(1, plan.excludedPaidCount)
        assertTrue(plan.blockedModelCount >= 2)
    }

    @Test
    fun eligibleRouteHidesBanner() {
        val free = model("free-model:free", zeroPrice)
        val provider = openRouter(listOf(free))
        val now = 1_000_000L
        var settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(enabled = true, approvedModelIds = listOf(free.id)),
        ).grantConsent(provider, listOf(free), setOf(ConsentScope.PROBE, ConsentScope.CHAT))
        val credential = provider.resolvedCredentials().single()
        settings = settings.recordModelCheck(
            ModelCheck(
                providerId = provider.id,
                modelId = free.id,
                fingerprint = modelCheckFingerprint(credential.provider, free),
                checkedAt = now,
                durationMs = 100L,
                status = ModelCheckStatus.OK,
                credentialId = credential.credentialId,
            ),
        )

        val plan = settings.batchReleasePlan(now = now)

        assertEquals(1, plan.eligibleRouteCount)
        assertFalse(plan.showBanner)
        assertTrue(plan.confirmedFree.isEmpty())
    }

    @Test
    fun applyGrantsProbeAndChatOnlyAndUnknownNeedsAcknowledgement() {
        val free = model("free-model:free", zeroPrice)
        val unknown = model("llama-3.3-70b-versatile")
        val orProvider = openRouter(listOf(free))
        val groq = unknownProvider(listOf(unknown))
        val settings = Settings(providers = listOf(orProvider, groq))
        val plan = settings.batchReleasePlan(now = 1_000_000L)

        val withoutAck = settings.applyBatchRelease(plan, acknowledgedUnknownProviderIds = emptySet())
        assertTrue(withoutAck.hasChatConsent(orProvider, free))
        assertTrue(withoutAck.hasProbeConsent(orProvider, free))
        assertFalse(withoutAck.hasChatConsent(groq, unknown))
        assertFalse(withoutAck.hasProgrammingConsent(orProvider, free))
        assertTrue(withoutAck.freeRouter.enabled)
        assertEquals(ModelSelectionMode.AUTO, withoutAck.freeRouter.selectionMode)
        assertTrue(free.id in withoutAck.freeRouter.approvedModelIds)
        assertFalse(unknown.id in withoutAck.freeRouter.approvedModelIds)

        val withAck = settings.applyBatchRelease(plan, acknowledgedUnknownProviderIds = setOf(groq.id))
        assertTrue(withAck.hasChatConsent(groq, unknown))
        assertFalse(withAck.hasProgrammingConsent(groq, unknown))
        assertTrue(unknown.id in withAck.freeRouter.approvedModelIds)
    }

    @Test
    fun probeCandidatesAreCappedAtBudgetShape() {
        val many = (1..20).map { model("free-$it:free", zeroPrice) }
        val settings = Settings(providers = listOf(openRouter(many)))

        val plan = settings.batchReleasePlan(now = 1_000_000L)

        assertEquals(BATCH_MAX_PROBES_PER_PROVIDER, plan.confirmedFree.count { it.needsProbe })
        assertTrue(plan.probeCount <= BATCH_MAX_PROBES_TOTAL)
    }

    @Test
    fun excludedAndPaidModelsNeverEnterBatch() {
        val excluded = model("excluded:free", zeroPrice)
        val paid = model("paid", ModelPricing(prompt = "0", completion = "variable"))
        val settings = Settings(
            providers = listOf(openRouter(listOf(excluded, paid))),
            freeRouter = FreeRouterSettings(excludedModelIds = listOf(excluded.id)),
        )

        val plan = settings.batchReleasePlan(now = 1_000_000L)

        assertTrue(plan.confirmedFree.isEmpty())
        assertTrue(plan.unknownCost.isEmpty())
        assertEquals(1, plan.excludedPaidCount)
        assertFalse(plan.showBanner)
    }
}
