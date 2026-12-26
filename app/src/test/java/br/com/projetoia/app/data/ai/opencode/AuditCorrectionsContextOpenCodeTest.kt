package br.com.projetoia.app.data.ai.opencode

import br.com.projetoia.app.data.ai.ConsentScope
import br.com.projetoia.app.data.ai.ModelCheck
import br.com.projetoia.app.data.ai.ModelCheckStatus
import br.com.projetoia.app.data.ai.ToolCapabilityLevel
import br.com.projetoia.app.data.ai.grantConsent
import br.com.projetoia.app.data.ai.isProvenContextFailure
import br.com.projetoia.app.data.ai.modelCheckFingerprint
import br.com.projetoia.app.data.ai.recordModelCheck
import br.com.projetoia.app.data.ai.resolvedCredentials
import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderHttpException
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Audit corrections (Fases 1-3), Tarefa 4: Alto 5 — OpenCode step estimate
 * carries a safety margin and context failover never tries a smaller or
 * unknown window than the route that failed for context.
 */
class AuditCorrectionsContextOpenCodeTest {
    private val now = 1_800_700_000_000L

    private fun buildSettings(providers: List<ProviderSetting>): Settings {
        val allIds = providers.flatMap { it.models }.map { it.id }
        var settings = Settings(
            providers = providers,
            freeRouter = FreeRouterSettings(
                enabled = true,
                approvedModelIds = allIds,
            ),
        )
        providers.forEach { provider ->
            settings = settings.grantConsent(
                provider,
                provider.models,
                setOf(ConsentScope.PROBE, ConsentScope.CHAT, ConsentScope.PROGRAMMING),
            )
            provider.resolvedCredentials().forEach { cred ->
                provider.models.forEach { model ->
                    settings = settings.recordModelCheck(
                        ModelCheck(
                            providerId = provider.id,
                            modelId = model.id,
                            fingerprint = modelCheckFingerprint(cred.provider, model),
                            checkedAt = now,
                            durationMs = 100L,
                            status = ModelCheckStatus.OK,
                            toolsVerified = true,
                            credentialId = cred.credentialId,
                            toolLevel = ToolCapabilityLevel.AGENT,
                            toolVerifiedAt = now,
                            agentToolStatus = ModelCheckStatus.OK,
                        ),
                    )
                }
            }
        }
        return settings
    }

    @Test
    fun stepEstimateAppliesSafetyMarginOverCharsPerFour() {
        val messages = listOf(UIMessage.user("x".repeat(40_000)))
        val estimated = estimateOpenCodeStepInputTokens(messages, emptyList())
        // Raw chars/4 would be ~10k; the margined estimate must exceed it.
        assertTrue(estimated > 12_000)
    }

    @Test
    fun contextSuspectAndFloorSemantics() {
        assertTrue(isContextSuspectFailure(ProviderHttpException(400), 400))
        assertTrue(isContextSuspectFailure(ProviderHttpException(413), 413))
        // Generic 400/422 is suspect, never proven; 413/wording is proven.
        assertFalse(isProvenContextFailure(ProviderHttpException(400), 400))
        assertFalse(isProvenContextFailure(ProviderHttpException(422), 422))
        assertTrue(isProvenContextFailure(ProviderHttpException(413), 413))
        assertTrue(isProvenContextFailure(IOException("context_length_exceeded"), null))
        // Full floor only when proven; generic earns the step estimate only.
        assertEquals(131_072, contextFloorForFailure(true, 131_072, 40_000))
        assertEquals(40_000, contextFloorForFailure(false, 131_072, 40_000))
        // Floor clears after a proven reduction (compaction), else persists.
        assertEquals(131_072, decayedContextFailureFloor(131_072, 40_000, 45_000))
        assertEquals(0, decayedContextFailureFloor(131_072, 40_000, 20_000))
        assertTrue(isContextSuspectFailure(IOException("context_length_exceeded"), null))
        assertFalse(isContextSuspectFailure(ProviderHttpException(429), 429))
        assertFalse(isContextSuspectFailure(IOException("connection reset"), null))

        assertTrue(contextFloorAllows(131_072, 131_072))
        assertTrue(contextFloorAllows(262_144, 131_072))
        assertFalse(contextFloorAllows(65_536, 131_072))
        // Unknown window never satisfies a proven floor.
        assertFalse(contextFloorAllows(null, 131_072))
        assertTrue(contextFloorAllows(null, 0))
    }

    @Test
    fun contextFailureNeverFailsOverToSmallerWindow() = runBlocking {
        val mPrimary = Model(
            modelId = "anthropic/claude-sonnet-4",
            displayName = "Primary 128k",
            chatSupported = true,
            contextLength = 131_072,
            maxOutputTokens = 8_192,
        )
        val mEqual = Model(
            modelId = "deepseek/deepseek-r1",
            displayName = "Equal 128k",
            chatSupported = true,
            contextLength = 131_072,
            maxOutputTokens = 8_192,
        )
        val mSmaller = Model(
            modelId = "qwen/qwen3-coder",
            displayName = "Smaller 64k",
            chatSupported = true,
            contextLength = 65_536,
            maxOutputTokens = 8_192,
        )
        // Equal window shares the primary's provider, so plain provider
        // diversification would pick the smaller other-provider route next;
        // the proven-context floor must exclude it after the primary's 413.
        val pMain = ProviderSetting.OpenAI(
            name = "MainAPI",
            baseUrl = "https://main.test/v1",
            apiKey = "fake-main-key",
            models = listOf(mPrimary, mEqual),
        )
        val pOther = ProviderSetting.OpenAI(
            name = "OtherAPI",
            baseUrl = "https://other.test/v1",
            apiKey = "fake-other-key",
            models = listOf(mSmaller),
        )
        val settings = buildSettings(listOf(pMain, pOther))
        val called = mutableListOf<Uuid>()
        val router = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = { setting ->
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) =
                        emptyList<Model>()

                    override suspend fun streamText(
                        providerSetting: ProviderSetting,
                        messages: List<UIMessage>,
                        params: TextGenerationParams,
                    ) = error("unused")

                    override suspend fun generateText(
                        providerSetting: ProviderSetting,
                        messages: List<UIMessage>,
                        params: TextGenerationParams,
                    ): TextGenerationResult {
                        called += params.model.id
                        if (params.model.id == mPrimary.id) {
                            throw ProviderHttpException(413)
                        }
                        return TextGenerationResult(
                            "id",
                            params.model.modelId,
                            UIMessage(
                                role = MessageRole.ASSISTANT,
                                parts = listOf(UIMessagePart.Text("ok")),
                            ),
                        )
                    }
                }
            },
            status = MutableStateFlow(null),
            task = "step",
            selectedModelId = null,
            conversationId = Uuid.random(),
            now = { now + 1_000L },
        )
        val plan = router.initializeSession()
        assertEquals(mPrimary.id, plan.primary.model.id)
        val result = router.completeStep(
            OpenAiBridgeRequest(
                mPrimary.id.toString(),
                listOf(UIMessage.user("go")),
                emptyList(),
                2_048,
                false,
            ),
        )
        assertEquals("ok", result.message.toText())
        // The 64k route was never attempted; the equal 128k route served.
        assertEquals(listOf(mPrimary.id, mEqual.id), called)
        assertEquals(mEqual.id, router.activeRoute!!.model.id)
        assertEquals(
            SessionSwitchReason.CONTEXT,
            router.stepTelemetry.last { it.succeeded }.switchReason,
        )
    }

    @Test
    fun generic400DoesNotBanSessionToLargerWindows() = runBlocking {
        val mPrimary = Model(
            modelId = "anthropic/claude-sonnet-4", displayName = "Primary 128k",
            chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192,
        )
        val mEqual = Model(
            modelId = "deepseek/deepseek-r1", displayName = "Equal 128k",
            chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192,
        )
        val mSmaller = Model(
            modelId = "qwen/qwen3-coder", displayName = "Smaller 64k",
            chatSupported = true, contextLength = 65_536, maxOutputTokens = 8_192,
        )
        val pMain = ProviderSetting.OpenAI(
            name = "MainAPI", baseUrl = "https://main.test/v1",
            apiKey = "fake-main", models = listOf(mPrimary, mEqual),
        )
        val pOther = ProviderSetting.OpenAI(
            name = "OtherAPI", baseUrl = "https://other.test/v1",
            apiKey = "fake-other", models = listOf(mSmaller),
        )
        val settings = buildSettings(listOf(pMain, pOther))
        val called = mutableListOf<Uuid>()
        val router = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = { setting ->
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) =
                        emptyList<Model>()
                    override suspend fun streamText(
                        providerSetting: ProviderSetting,
                        messages: List<UIMessage>,
                        params: TextGenerationParams,
                    ) = error("unused")
                    override suspend fun generateText(
                        providerSetting: ProviderSetting,
                        messages: List<UIMessage>,
                        params: TextGenerationParams,
                    ): TextGenerationResult {
                        called += params.model.id
                        // Generic 400: could be schema/capability, not context.
                        if (params.model.id == mPrimary.id) throw ProviderHttpException(400)
                        return TextGenerationResult(
                            "id", params.model.modelId,
                            UIMessage(
                                role = MessageRole.ASSISTANT,
                                parts = listOf(UIMessagePart.Text("ok")),
                            ),
                        )
                    }
                }
            },
            status = MutableStateFlow(null),
            task = "step",
            selectedModelId = null,
            conversationId = Uuid.random(),
            now = { now + 1_000L },
        )
        assertEquals(mPrimary.id, router.initializeSession().primary.model.id)
        val result = router.completeStep(
            OpenAiBridgeRequest(mPrimary.id.toString(), listOf(UIMessage.user("go")), emptyList(), 2_048, false),
        )
        assertEquals("ok", result.message.toText())
        // Only the failed route is excluded: the smaller other-provider
        // route serves next instead of being banned by a session floor.
        assertEquals(listOf(mPrimary.id, mSmaller.id), called)
        assertEquals(
            SessionSwitchReason.FAILURE,
            router.stepTelemetry.last { it.succeeded }.switchReason,
        )
    }
}
