package br.com.projetoia.app.data.ai

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderHttpException
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Modelos v2: automatic exhaustion falls back visibly to the manual model. */
class ManualFallbackTest {
    private fun route(name: String, modelId: String, manual: Boolean = false): FreeRoute {
        val model = Model(
            modelId = modelId,
            displayName = modelId,
            chatSupported = true,
            // The manual fallback is automatic spending: it must satisfy
            // the same allowed check (no paid price) as the pool. The
            // factory additionally requires confirmed-free/current trust.
            pricing = null,
        )
        val provider = ProviderSetting.OpenAI(
            name = name,
            baseUrl = "https://${name.lowercase()}.test/v1",
            apiKey = "key",
            models = listOf(model),
        )
        return FreeRoute(
            provider = provider,
            model = model,
            credentialId = "cred-$name",
            selectionReason = if (manual) {
                AutoSelectionReason.MANUAL_FALLBACK
            } else {
                AutoSelectionReason.BEST_AVAILABLE
            },
            predictedTtftP75Ms = 350.0,
            contextTier = if (manual) 3 else 0,
            isManualFallback = manual,
        )
    }

    @Test
    fun manualModelRunsLastAndVisiblyAfterAutomatic429s() = runBlocking {
        val auto1 = route("AutoA", "auto-1")
        val auto2 = route("AutoB", "auto-2")
        val manual = route("Manual", "manual-model", manual = true)
        val attempted = mutableListOf<String>()
        val status = MutableStateFlow<String?>(null)
        val router = FreeRoutingProvider(
            resolve = {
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
                    ) = flow<StreamChunk> {
                        attempted += params.model.modelId
                        if (params.model.modelId == "manual-model") {
                            emit(StreamChunk.TextDelta("t", "manual ok"))
                            emit(StreamChunk.Finish(finishReason = "stop"))
                        } else {
                            throw ProviderHttpException(429, retryAfterMs = 60_000)
                        }
                    }
                }
            },
            candidates = listOf(auto1, auto2, manual),
            status = status,
        )

        val chunks = router.streamText(
            auto1.provider,
            listOf(UIMessage.user("hi")),
            TextGenerationParams(auto1.model),
        ).toList()

        assertEquals(listOf("auto-1", "auto-2", "manual-model"), attempted)
        assertEquals(
            "manual ok",
            chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
        )
        assertTrue(status.value.orEmpty().contains("modelo manual"))
        assertEquals(AutoSelectionReason.MANUAL_FALLBACK, router.activeSelectionReason)
    }
}
