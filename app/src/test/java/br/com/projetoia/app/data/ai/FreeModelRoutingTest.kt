package br.com.projetoia.app.data.ai

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.*
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class FreeModelRoutingTest {
    @Test fun staleAudioAndSafetyApprovalsAreIgnoredByTheRouter() {
        val speech = Model(modelId = "canopylabs/orpheus-v1-english", chatSupported = true)
        val safety = Model(modelId = "meta-llama/llama-prompt-guard-2-22m", chatSupported = true)
        val chat = Model(modelId = "openai/gpt-oss-120b")
        val provider = ProviderSetting.OpenAI(baseUrl = "https://api.groq.com/openai/v1", apiKey = "test", models = listOf(speech, safety, chat))
        val settings = br.com.projetoia.app.data.datastore.Settings(
            providers = listOf(provider),
            freeRouter = br.com.projetoia.app.data.datastore.FreeRouterSettings(enabled = true),
        ).withProviderTrust(provider, chat = true)
        val checked = settings.recordModelCheck(
            ModelCheck(provider.id, chat.id, modelCheckFingerprint(provider, chat), 1L, 1L, ModelCheckStatus.OK),
        )
        assertEquals(listOf(chat.id), checked.automaticRoutes("Oi").map { it.model.id })
    }

    private fun route(id: String = "example/free"): FreeRoute {
        val model = Model(modelId = id, contextLength = 8192, chatSupported = true)
        val provider = ProviderSetting.OpenAI(name = id, baseUrl = "https://example.test/v1", apiKey = "fake-test-key", models = listOf(model))
        return FreeRoute(provider, model, credentialId = "cred-${provider.id}")
    }
    private fun fake(run: suspend () -> Unit) = object : Provider<ProviderSetting> {
        override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
        override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = error("unused")
        override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow<StreamChunk> { run(); emit(StreamChunk.TextDelta("text", "ok")) }
    }

    @Test fun rejectsPositivePriceModelsEvenIfApproved() {
        val provider = ProviderSetting.OpenAI(baseUrl = "https://openrouter.ai/api/v1", apiKey = "test")
        val paid = Model(
            modelId = "vendor/paid", chatSupported = true,
            pricing = ModelPricing(prompt = "0.000001", completion = "0.000002"),
        )
        assertFalse(isAutomaticRouteCandidate(provider, paid))
        // A ":free" name without readable zero pricing is not confirmed free.
        val namedFree = Model(modelId = "vendor/model:free", chatSupported = true)
        val settings = br.com.projetoia.app.data.datastore.Settings(providers = listOf(provider))
        assertFalse(settings.isConfirmedFreeProbe(provider, namedFree))
        val zeroPriced = namedFree.copy(pricing = ModelPricing(prompt = "0", completion = "0"))
        assertTrue(settings.isConfirmedFreeProbe(provider, zeroPriced))
        assertEquals(CostState.ZERO_PRICE_CONFIRMED, settings.costState(provider, zeroPriced))
        assertEquals(CostState.PAID_OR_UNKNOWN_BLOCKED, settings.costState(provider, paid))
    }

    @Test fun movesToNextModelOnQuotaFailure() = runBlocking {
        val first = route(); val second = route("other/free")
        var calls = 0
        val router = FreeRoutingProvider({ provider -> fake { calls++; if (provider.id == first.provider.id) error("HTTP 429 quota exhausted") } }, listOf(first, second), MutableStateFlow(null))
        val chunks = router.streamText(first.provider, emptyList(), TextGenerationParams(first.model)).toList()
        assertEquals(2, calls)
        assertEquals(second.model.id, router.activeModelId)
        assertEquals(1, chunks.size)
    }

    @Test fun exhaustedCreditDoesNotRequirePaymentOrStopOtherFreeRoutes() = runBlocking {
        val first = route(); val second = route("other/free")
        var calls = 0
        val router = FreeRoutingProvider({ provider -> fake { calls++; if (provider.id == first.provider.id) error("HTTP 402 credits exhausted") } }, listOf(first, second), MutableStateFlow(null))
        router.streamText(first.provider, emptyList(), TextGenerationParams(first.model)).toList()
        assertEquals(2, calls)
        assertEquals(second.model.id, router.activeModelId)
    }

    @Test fun cancellationDoesNotStartAnotherModel() = runBlocking {
        val first = route(); val second = route(); var calls = 0
        val router = FreeRoutingProvider({ fake { calls++; throw CancellationException("stopped") } }, listOf(first, second), MutableStateFlow(null))
        try { router.streamText(first.provider, emptyList(), TextGenerationParams(first.model)).toList(); fail("Expected cancellation") } catch (_: CancellationException) { }
        assertEquals(1, calls)
    }

    // Pre-commit buffering contract: a tool call is held until validated and
    // never emitted live, so a connection lost mid-call has emitted nothing
    // to the consumer and may fail over. Partial output is still never
    // replayed: the consumer must observe zero chunks from either attempt,
    // and the exhausted pool reports the original failure as cause.
    @Test fun heldToolCallIsNeverEmittedAndFailsOverPreCommit() = runBlocking {
        val first = route(); val second = route(); var calls = 0
        val broken = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = error("unused")
            override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow<StreamChunk> { calls++; emit(StreamChunk.ToolCallStart("tool", "write_file")); throw IOException("connection lost") }
        }
        val router = FreeRoutingProvider({ broken }, listOf(first, second), MutableStateFlow(null), transientRetryDelayMs = 0)
        val emitted = mutableListOf<StreamChunk>()
        try {
            router.streamText(first.provider, emptyList(), TextGenerationParams(first.model)).collect { emitted += it }
            fail("Expected interruption")
        } catch (error: IllegalStateException) {
            assertTrue(error.cause is IOException)
        }
        // Network failure skips the whole provider this request; both routes
        // get the transient retry round (2 routes x 2 rounds), still zero emitted.
        assertEquals(4, calls)
        assertTrue("held tool call must never reach the consumer", emitted.isEmpty())
    }

    @Test fun doesNotSendImageContextToTextOnlyFallback() = runBlocking {
        val first = route().let { it.copy(model = it.model.copy(inputModalities = listOf(Modality.TEXT, Modality.IMAGE))) }
        val second = route(); var calls = 0
        val router = FreeRoutingProvider({ fake { calls++; error("HTTP 429") } }, listOf(first, second), MutableStateFlow(null), transientRetryDelayMs = 0)
        val imageTurn = listOf(UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Image(url = "file:///tmp/img.png"))))
        try { router.streamText(first.provider, imageTurn, TextGenerationParams(first.model)).toList(); fail("Expected unavailability") } catch (_: IllegalStateException) { }
        // The transient retry round retries the same vision route, never the text-only one.
        assertEquals(2, calls)
    }

    @Test fun codingTasksPreferCodingModels() {
        assertTrue(routeScore(Model(modelId = "qwen/coder", abilities = listOf(ModelAbility.TOOL)), "Corrija o código do repositório") > routeScore(Model(modelId = "general"), "Corrija o código do repositório"))
    }

    @Test fun liveToolVerificationOverridesMissingCatalogMetadata() = runBlocking {
        val base = route()
        val verified = base.copy(toolsVerified = true)
        var calls = 0
        val router = FreeRoutingProvider(
            resolve = { fake { calls++ } },
            candidates = listOf(verified),
            status = MutableStateFlow(null),
        )
        val tool = Tool(name = "probe", description = "", execute = { emptyList() })
        router.streamText(base.provider, emptyList(), TextGenerationParams(base.model, tools = listOf(tool))).toList()
        assertEquals(1, calls)
        assertEquals(base.model.id, router.activeModelId)
    }
    @Test fun authFailureSkipsOtherModelsUsingTheSameProviderKey() = runBlocking {
        val first = route()
        val sibling = FreeRoute(first.provider, first.model.copy(id = kotlin.uuid.Uuid.random(), modelId = "sibling"), credentialId = first.credentialId)
        val fallback = route("fallback")
        val calls = mutableListOf<kotlin.uuid.Uuid>()
        val router = FreeRoutingProvider({ provider -> fake {
            calls += provider.id
            if (provider.id == first.provider.id) throw me.rerere.ai.provider.ProviderHttpException(401)
        } }, listOf(first, sibling, fallback), MutableStateFlow(null))
        router.streamText(first.provider, emptyList(), TextGenerationParams(first.model)).toList()
        assertEquals(listOf(first.provider.id, fallback.provider.id), calls)
    }

    @Test fun telemetryFailureCannotFailACompletedResponse() = runBlocking {
        val first = route()
        var calls = 0
        val router = FreeRoutingProvider({ fake { calls++ } }, listOf(first, route("backup")), MutableStateFlow(null),
            observe = { _, _ -> throw IOException("storage unavailable") })
        assertEquals(1, router.streamText(first.provider, emptyList(), TextGenerationParams(first.model)).toList().size)
        assertEquals(1, calls)
    }


    // Renan's device, 27/12: first message answered, second died with a
    // generic banner. A tiny pool whose only route fails transiently once
    // (keyless rate limit) must get one more round instead of dying.
    @Test fun singleRouteTransientFailureRetriesOnceAndAnswers() = runBlocking {
        val only = route(); var calls = 0
        val router = FreeRoutingProvider(
            { fake { calls++; if (calls == 1) throw ProviderHttpException(429) } },
            listOf(only), MutableStateFlow(null), transientRetryDelayMs = 0,
        )
        val chunks = router.streamText(only.provider, emptyList(), TextGenerationParams(only.model)).toList()
        assertEquals(2, calls)
        assertEquals(1, chunks.size)
    }

    @Test fun longProviderRetryAfterIsRespectedNotWaitedOut() = runBlocking {
        val only = route(); var calls = 0
        val router = FreeRoutingProvider(
            { fake { calls++; throw ProviderHttpException(429, retryAfterMs = 60_000) } },
            listOf(only), MutableStateFlow(null), transientRetryDelayMs = 0,
        )
        try {
            router.streamText(only.provider, emptyList(), TextGenerationParams(only.model)).toList()
            fail("Expected unavailability")
        } catch (error: IllegalStateException) {
            assertTrue(error.message!!.contains("limite de uso"))
            assertTrue(error.message!!.contains("60 segundos"))
        }
        assertEquals(1, calls)
    }

    @Test fun exhaustedMessageNamesDominantReason() {
        val message = exhaustedRoutesMessage(
            IOException("boom"), null,
            listOf(FailureClass.SERVER_ERROR, FailureClass.SERVER_ERROR, FailureClass.TIMEOUT),
        )
        assertTrue(message.contains("erro do servidor"))
    }
}
