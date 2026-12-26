package br.com.projetoia.app.data.ai.opencode

import br.com.projetoia.app.data.ai.ConsentScope
import br.com.projetoia.app.data.ai.FailureClass
import br.com.projetoia.app.data.ai.ModelCheck
import br.com.projetoia.app.data.ai.ModelCheckStatus
import br.com.projetoia.app.data.ai.ModelSelectionMode
import br.com.projetoia.app.data.ai.RouteObservation
import br.com.projetoia.app.data.ai.TelemetryMode
import br.com.projetoia.app.data.ai.ToolCapabilityLevel
import br.com.projetoia.app.data.ai.grantConsent
import br.com.projetoia.app.data.ai.modelCheckFingerprint
import br.com.projetoia.app.data.ai.recordModelCheck
import br.com.projetoia.app.data.ai.recordRouteObservation
import br.com.projetoia.app.data.ai.resolvedCredentials
import br.com.projetoia.app.data.ai.revokeConsent
import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import kotlin.uuid.Uuid

class Phase3Slice3SessionGatewayTest {
    private val now = 1_800_500_000_000L

    private fun readTool(): Tool = Tool(
        name = "read",
        description = "Read a file inside the project",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    putJsonObject("path") { put("type", "string") }
                },
                required = listOf("path"),
            )
        },
        execute = { error("never executed in gateway") },
    )

    private fun buildSettings(
        providers: List<ProviderSetting>,
        selectionMode: ModelSelectionMode = ModelSelectionMode.AUTO,
    ): Settings {
        val allIds = providers.flatMap { it.models }.map { it.id }
        var s = Settings(
            providers = providers,
            freeRouter = FreeRouterSettings(
                enabled = true,
                approvedModelIds = allIds,
                selectionMode = selectionMode,
            ),
        )
        providers.forEach { p ->
            s = s.grantConsent(p, p.models, setOf(ConsentScope.PROBE, ConsentScope.CHAT, ConsentScope.PROGRAMMING))
            p.resolvedCredentials().forEach { cred ->
                p.models.forEach { m ->
                    s = s.recordModelCheck(
                        ModelCheck(
                            providerId = p.id,
                            modelId = m.id,
                            fingerprint = modelCheckFingerprint(cred.provider, m),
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
        return s
    }

    @Test
    fun primaryStaysFixedAcrossStepsAndBlocksUnauthorizedOpenCodeModelSwitches() = runBlocking {
        val mPrimary = Model(modelId = "anthropic/claude-sonnet-4", displayName = "Primary", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val mFallback = Model(modelId = "qwen/qwen3-coder", displayName = "Fallback", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val mSmall = Model(modelId = "google/gemini-2.5-flash", displayName = "SmallFast", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)

        val p1 = ProviderSetting.OpenAI(name = "P1", baseUrl = "https://p1.test/v1", apiKey = "sk-secret-p1", models = listOf(mPrimary))
        val p2 = ProviderSetting.OpenAI(name = "P2", baseUrl = "https://p2.test/v1", apiKey = "sk-secret-p2", models = listOf(mFallback))
        val p3 = ProviderSetting.OpenAI(name = "P3", baseUrl = "https://p3.test/v1", apiKey = "sk-secret-p3", models = listOf(mSmall))

        var settings = buildSettings(listOf(p1, p2, p3))
        val c3 = p3.resolvedCredentials().single()
        settings = settings.recordRouteObservation(
            br.com.projetoia.app.data.ai.FreeRoute(c3.provider, mSmall, credentialId = c3.credentialId),
            RouteObservation(succeeded = true, durationMs = 150L, meaningfulTtftMs = 150L, mode = TelemetryMode.PROGRAMMING),
            now = now,
        )

        val calledModels = mutableListOf<Uuid>()
        val router = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = {
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = error("unused")
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                        calledModels += params.model.id
                        return TextGenerationResult(
                            "id",
                            params.model.modelId,
                            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("done"))),
                            usage = TokenUsage(promptTokens = 100, completionTokens = 20, totalTokens = 120),
                        )
                    }
                }
            },
            status = MutableStateFlow(null),
            task = "Refatorar módulo",
            selectedModelId = null,
            conversationId = Uuid.random(),
            now = { now + 1_000L },
        )

        val plan = router.initializeSession()
        assertEquals(mPrimary.id, plan.primary.model.id)
        assertEquals(mSmall.id, plan.smallModel.model.id)

        // Step 1: OpenCode asks for primary -> runs on primary.
        router.completeStep(OpenAiBridgeRequest(mPrimary.id.toString(), listOf(UIMessage.user("step 1")), emptyList(), 2_048, false))
        // Step 2: OpenCode tries to switch unilaterally to mFallback -> IGNORED, stays on fixed primary!
        router.completeStep(OpenAiBridgeRequest(mFallback.id.toString(), listOf(UIMessage.user("step 2")), emptyList(), 2_048, false))
        // Step 3: OpenCode asks for the approved small_model slot -> uses smallModel without unseating primary!
        router.completeStep(OpenAiBridgeRequest(mSmall.id.toString(), listOf(UIMessage.user("title")), emptyList(), 512, false))
        // Step 4: Back to main work -> still on primary!
        router.completeStep(OpenAiBridgeRequest(mPrimary.id.toString(), listOf(UIMessage.user("step 4")), emptyList(), 2_048, false))

        assertEquals(listOf(mPrimary.id, mPrimary.id, mSmall.id, mPrimary.id), calledModels)
        assertTrue(router.stepTelemetry.all { it.switchReason == SessionSwitchReason.NONE && it.succeeded })
        assertEquals(listOf(false, false, true, false), router.stepTelemetry.map { it.isSmallModel })
    }

    @Test
    fun sessionSwitchesOnlyOnContextGrowthQuotaFailureOrInvalidationAndNeverOverridesPinned() = runBlocking {
        // Primary has higher code score (92) but 64k context; Fallback has 128k context + reasoning (outranks Third deterministically).
        val mPrimary64k = Model(modelId = "anthropic/claude-sonnet-4", displayName = "Primary 64k", chatSupported = true, contextLength = 65_536, maxOutputTokens = 8_192, abilities = listOf(ModelAbility.REASONING))
        val mFallback128k = Model(modelId = "qwen/qwen3-coder", displayName = "Fallback 128k", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192, abilities = listOf(ModelAbility.REASONING))
        val mThird128k = Model(modelId = "deepseek/deepseek-v3", displayName = "Third 128k", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)

        val p1 = ProviderSetting.OpenAI(name = "P1", baseUrl = "https://p1.test/v1", apiKey = "sk-p1", models = listOf(mPrimary64k))
        val p2 = ProviderSetting.OpenAI(name = "P2", baseUrl = "https://p2.test/v1", apiKey = "sk-p2", models = listOf(mFallback128k))
        val p3 = ProviderSetting.OpenAI(name = "P3", baseUrl = "https://p3.test/v1", apiKey = "sk-p3", models = listOf(mThird128k))

        val settingsRef = AtomicReference(buildSettings(listOf(p1, p2, p3)))
        var failP2With429 = false
        val called = mutableListOf<Uuid>()

        val router = OpenCodeSessionRouter(
            settingsProvider = { settingsRef.get() },
            resolveProvider = { setting ->
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = error("unused")
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                        called += params.model.id
                        if (setting.id == p2.id && failP2With429) {
                            throw ProviderHttpException(429, retryAfterMs = 60_000L)
                        }
                        return TextGenerationResult(
                            "ok",
                            params.model.modelId,
                            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("ok"))),
                        )
                    }
                }
            },
            status = MutableStateFlow(null),
            task = "Implement feature",
            selectedModelId = null,
            conversationId = Uuid.random(),
            observe = { route, obs ->
                settingsRef.set(settingsRef.get().recordRouteObservation(route, obs, now = now + 2_000L))
            },
            now = { now + 2_000L },
        )

        val plan = router.initializeSession()
        assertEquals(mPrimary64k.id, plan.primary.model.id)

        // Step 1: Huge prompt (~70k tokens) + 4k output > 64k primary -> switches to 128k fallback with CONTEXT!
        val largeCode = "a".repeat(280_000) // ~70,000 tokens
        router.completeStep(OpenAiBridgeRequest(mPrimary64k.id.toString(), listOf(UIMessage.user(largeCode)), listOf(readTool()), 4_096, false))
        assertEquals(mFallback128k.id, called.last())
        assertEquals(SessionSwitchReason.CONTEXT, router.stepTelemetry.last().switchReason)
        assertTrue(router.stepTelemetry.last().requiredContextTokens > 65_536)

        // Step 2: OpenCode sends its configured main model id; active main (P2) hits 429 quota -> fails over to P3 with QUOTA!
        failP2With429 = true
        router.completeStep(OpenAiBridgeRequest(mPrimary64k.id.toString(), listOf(UIMessage.user("continue")), listOf(readTool()), 4_096, false))
        assertEquals(mThird128k.id, called.last())
        assertEquals(SessionSwitchReason.QUOTA, router.stepTelemetry.last().switchReason)

        // Step 3: Consent revoked for P3 (invalidation!) -> switches with INVALIDATION via ranking!
        settingsRef.set(settingsRef.get().revokeConsent(p3, mThird128k, ConsentScope.PROGRAMMING))
        failP2With429 = false
        router.completeStep(OpenAiBridgeRequest(mPrimary64k.id.toString(), listOf(UIMessage.user("small final check")), emptyList(), 2_048, false))
        assertEquals(SessionSwitchReason.INVALIDATION, router.stepTelemetry.last().switchReason)
        assertFalse(router.stepTelemetry.last().modelId == mThird128k.id)

        // Verify PINNED mode NEVER switches away on context overflow or invalidation.
        val pinnedSettings = buildSettings(listOf(p1, p2), selectionMode = ModelSelectionMode.PINNED)
        val pinnedRouter = OpenCodeSessionRouter(
            settingsProvider = { pinnedSettings },
            resolveProvider = { error("must fail before dispatching another model") },
            status = MutableStateFlow(null),
            task = "Pinned work",
            selectedModelId = mPrimary64k.id,
            conversationId = Uuid.random(),
            now = { now + 2_000L },
        )
        pinnedRouter.initializeSession()
        try {
            pinnedRouter.completeStep(OpenAiBridgeRequest(mPrimary64k.id.toString(), listOf(UIMessage.user(largeCode)), emptyList(), 4_096, false))
            fail("Pinned model with insufficient context must fail visibly, never switch")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("fixado"))
        }
    }

    @Test
    fun failoverHappensOnlyBeforeToolCallEmittedAndNeverRepeatsExecutedStepsOrLeaksSecrets() = runBlocking {
        val m1 = Model(modelId = "anthropic/claude-sonnet-4", displayName = "Primary", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val m2 = Model(modelId = "qwen/qwen3-coder", displayName = "Backup", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val secretKey1 = "sk-top-secret-provider-key-111"
        val secretKey2 = "sk-top-secret-provider-key-222"
        val p1 = ProviderSetting.OpenAI(name = "P1", baseUrl = "https://p1.test/v1", apiKey = secretKey1, models = listOf(m1))
        val p2 = ProviderSetting.OpenAI(name = "P2", baseUrl = "https://p2.test/v1", apiKey = secretKey2, models = listOf(m2))
        val settings = buildSettings(listOf(p1, p2))
        val tool = readTool()
        val secretProjectSnippet = "CONFIDENTIAL_PROJECT_TOKEN_XYZ_987"

        var step1P1Calls = 0
        var step2P2Calls = 0
        val router = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = { setting ->
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = error("unused")
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                        val hasToolResult = messages.any { m -> m.getTools().any { it.output.isNotEmpty() } }
                        if (!hasToolResult) {
                            // Step 1: Primary emits INVALID tool call (missing required "path") -> failover BEFORE emitting to OpenCode!
                            if (setting.id == p1.id) {
                                step1P1Calls++
                                return TextGenerationResult(
                                    "bad-1",
                                    m1.modelId,
                                    UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Tool("call-bad", "read", "{}"))),
                                )
                            }
                            return TextGenerationResult(
                                "good-1",
                                m2.modelId,
                                UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Tool("call-1", "read", """{"path":"README.md"}"""))),
                            )
                        } else {
                            // Step 2: After call-1 was executed, if a broken route tries to repeat executed call-1, reject!
                            step2P2Calls++
                            if (step2P2Calls == 1 && setting.id == p2.id) {
                                return TextGenerationResult(
                                    "dup-call",
                                    m2.modelId,
                                    UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Tool("call-1", "read", """{"path":"README.md"}"""))),
                                )
                            }
                            return TextGenerationResult(
                                "final-2",
                                params.model.modelId,
                                UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("All done"))),
                            )
                        }
                    }
                }
            },
            status = MutableStateFlow(null),
            task = "Read project file",
            selectedModelId = null,
            conversationId = Uuid.random(),
            now = { now + 3_000L },
        )

        val plan = router.initializeSession()

        // Step 1: OpenCode receives ONLY the valid tool call from backup (never the invalid tool call!).
        val step1Res = router.completeStep(
            OpenAiBridgeRequest(m1.id.toString(), listOf(UIMessage.user("Inspect $secretProjectSnippet")), listOf(tool), 2_048, false),
        )
        assertEquals(1, step1P1Calls)
        assertEquals(listOf("call-1"), step1Res.message.getTools().map { it.toolCallId })
        assertEquals(m2.id, router.activeRoute!!.model.id)

        // Step 2: OpenCode executed call-1 and sends tool_result back; duplicate call-1 attempt is rejected before returning!
        val executedHistory = listOf(
            UIMessage.user("Inspect $secretProjectSnippet"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call-1",
                        toolName = "read",
                        input = """{"path":"README.md"}""",
                        output = listOf(UIMessagePart.Text("file contents with $secretProjectSnippet")),
                    ),
                ),
            ),
        )
        val step2Res = router.completeStep(OpenAiBridgeRequest(m2.id.toString(), executedHistory, listOf(tool), 2_048, false))
        assertEquals("All done", step2Res.message.toText())

        // Telemetry is metadata-only: ZERO secrets and ZERO project content!
        val telemetryDump = router.stepTelemetry.joinToString("\n") { it.toString() }
        assertFalse(telemetryDump.contains(secretKey1))
        assertFalse(telemetryDump.contains(secretKey2))
        assertFalse(telemetryDump.contains(secretProjectSnippet))
        assertTrue(router.stepTelemetry.any { !it.succeeded && it.failureClass == FailureClass.INVALID_TOOL_CALL })

        // OpenCodeConfig passed to Linux contains ZERO provider keys.
        val configJson = OpenCodeConfig.content("http://127.0.0.1:49999/v1", plan.openCodeModels, plan.smallModelId)
        assertFalse(configJson.contains(secretKey1))
        assertFalse(configJson.contains(secretKey2))
        assertTrue(configJson.contains("{env:${OpenCodeConfig.TOKEN_ENV}}"))
    }

    @Test
    fun loopbackGatewayEnforcesTokenAndNeverLeaksProviderSecretsInResponsesOrErrors() = runBlocking(kotlinx.coroutines.Dispatchers.IO) {
        val secretKey = "sk-ultra-secret-must-never-enter-linux"
        val m = Model(modelId = "qwen/qwen3-coder", displayName = "Coder", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val p = ProviderSetting.OpenAI(name = "P", baseUrl = "https://p.test/v1", apiKey = secretKey, models = listOf(m))
        val settings = buildSettings(listOf(p))
        var failWithSecretMessage = false

        val router = OpenCodeSessionRouter(
            settingsProvider = { settings },
            resolveProvider = {
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = error("unused")
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                        if (failWithSecretMessage) {
                            throw IllegalStateException("Upstream failed with Authorization: Bearer $secretKey")
                        }
                        return TextGenerationResult("r1", m.modelId, UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("gateway-ok"))))
                    }
                }
            },
            status = MutableStateFlow(null),
            task = "Check gateway",
            selectedModelId = null,
            conversationId = Uuid.random(),
            now = { now + 4_000L },
        )
        router.initializeSession()

        coroutineScope {
            val gateway = OpenAiCompatGateway(this) { req -> router.completeStep(req) }
            val baseUrl = gateway.start()
            try {
                val endpoint = URL("$baseUrl/chat/completions")
                val body = """{"model":"${m.id}","messages":[{"role":"user","content":"ping"}],"stream":false}"""

                // 1. Missing/wrong token -> 401 Unauthorized.
                val unauth = (endpoint.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 5_000
                    readTimeout = 5_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer wrong-token")
                    outputStream.use { it.write(body.toByteArray()) }
                }
                assertEquals(401, unauth.responseCode)

                // 2. Valid token -> 200 OK with no-store header and clean completion.
                val okConn = (endpoint.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 5_000
                    readTimeout = 5_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer ${gateway.token}")
                    outputStream.use { it.write(body.toByteArray()) }
                }
                assertEquals(200, okConn.responseCode)
                assertEquals("no-store", okConn.getHeaderField("Cache-Control"))
                val okResponse = okConn.inputStream.bufferedReader().readText()
                assertTrue(okResponse.contains("gateway-ok"))
                assertFalse(okResponse.contains(secretKey))

                // 3. Provider exception containing API key -> gateway returns sanitized 502 without leaking secret!
                failWithSecretMessage = true
                val errConn = (endpoint.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 5_000
                    readTimeout = 5_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer ${gateway.token}")
                    outputStream.use { it.write(body.toByteArray()) }
                }
                assertEquals(502, errConn.responseCode)
                val errResponse = errConn.errorStream.bufferedReader().readText()
                assertFalse("Provider key must NEVER reach Linux over gateway error", errResponse.contains(secretKey))
            } finally {
                gateway.close()
            }
        }
    }
}
