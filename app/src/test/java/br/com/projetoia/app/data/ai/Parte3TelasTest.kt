package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.Settings
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelPricing
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Parte 3 (limpeza de telas): seletor de 3 opções, selo de custo e aviso sem confiança. */
class Parte3TelasTest {
    private fun model(id: String, pricing: ModelPricing? = null) =
        Model(modelId = id, displayName = id, chatSupported = true, pricing = pricing)

    private fun provider(models: List<Model>) = ProviderSetting.OpenAI(
        name = "Groq",
        baseUrl = "https://api.groq.com/openai/v1",
        apiKey = "test-key",
        enabled = true,
        models = models,
    )

    @Test
    fun selectorHighlightsExactlyOneOfThreeModes() {
        val auto = Settings().withAutomaticChatMode()
        assertEquals(
            ChatSelectorMode.AUTOMATIC,
            auto.chatSelectorMode(programmingConversation = false),
        )
        assertEquals(
            ChatSelectorMode.PINNED,
            auto.withPinnedModelSelection().chatSelectorMode(programmingConversation = false),
        )
        // Programming conversation wins over the chat selection mode.
        assertEquals(
            ChatSelectorMode.PROGRAMMING,
            auto.chatSelectorMode(programmingConversation = true),
        )
        assertEquals(
            ChatSelectorMode.PROGRAMMING,
            auto.withPinnedModelSelection().chatSelectorMode(programmingConversation = true),
        )
        // Router off = the selected model is what runs: pinned, never "automatic".
        val routerOff = auto.copy(freeRouter = auto.freeRouter.copy(enabled = false))
        assertEquals(
            ChatSelectorMode.PINNED,
            routerOff.chatSelectorMode(programmingConversation = false),
        )
    }

    @Test
    fun untrustedSaveWarnsOnceBeforeSaving() {
        assertTrue(needsUntrustedSaveWarning(trustChecked = false, warningShown = false))
        assertFalse(needsUntrustedSaveWarning(trustChecked = false, warningShown = true))
        assertFalse(needsUntrustedSaveWarning(trustChecked = true, warningShown = false))
        assertFalse(needsUntrustedSaveWarning(trustChecked = true, warningShown = true))
    }

    @Test
    fun costBadgeLabelIsHonestForEveryClass() {
        val paid = model("paid", ModelPricing(prompt = "0.001", completion = "0.002"))
        val unknown = model("unknown")
        val groq = provider(listOf(paid, unknown))
        val untrusted = Settings(providers = listOf(groq))
        assertEquals(ModelCostLabel.PAID, untrusted.modelCostLabel(groq, paid))
        assertEquals(ModelCostLabel.UNKNOWN, untrusted.modelCostLabel(groq, unknown))

        val trusted = untrusted.withProviderTrust(groq, chat = true, now = 1_000L)
        // Trust never relabels a paid price; unknown cost becomes authorized.
        assertEquals(ModelCostLabel.PAID, trusted.modelCostLabel(groq, paid))
        assertEquals(ModelCostLabel.PROVIDER_TRUSTED, trusted.modelCostLabel(groq, unknown))
    }
}
