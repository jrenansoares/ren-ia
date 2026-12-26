package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderHttpException
import me.rerere.ai.provider.ProviderResponseMetadata
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.RateLimitInfo
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class Phase1Slice1MetadataTest {
    private val model = Model(modelId = "openrouter/free", chatSupported = true)
    private val provider = ProviderSetting.OpenAI(
        name = "OpenRouter",
        baseUrl = "https://openrouter.ai/api/v1",
        apiKey = "sk-fake-secret-key-alpha",
        models = listOf(model),
    )

    private fun baseSettings(p: ProviderSetting = provider, models: List<Model> = p.models): Settings {
        val base = Settings(
            providers = listOf(p),
            freeRouter = FreeRouterSettings(
                enabled = true,
                approvedModelIds = models.map { it.id },
            ),
        ).grantConsent(p, models, setOf(ConsentScope.PROBE, ConsentScope.CHAT))
        var checked = base
        p.resolvedCredentials().forEach { cred ->
            models.forEach { m ->
                checked = checked.recordModelCheck(
                    ModelCheck(p.id, m.id, modelCheckFingerprint(cred.provider, m), 1L, 50L, ModelCheckStatus.OK, credentialId = cred.credentialId),
                )
            }
        }
        return checked
    }

    @Test
    fun failureClassesMapToExpectedCooldownScopes() {
        val auth = classifyRoutingFailure(httpStatus = 401)
        assertEquals(FailureClass.AUTH, auth.failureClass)
        assertEquals(CooldownScope.CREDENTIAL, auth.cooldownScope)

        val credits = classifyRoutingFailure(httpStatus = 402)
        assertEquals(FailureClass.BILLING_OR_CREDITS, credits.failureClass)
        assertEquals(CooldownScope.CREDENTIAL, credits.cooldownScope)

        val rateLimit = classifyRoutingFailure(httpStatus = 429, retryAfterMs = 95_000L)
        assertEquals(FailureClass.RATE_LIMIT, rateLimit.failureClass)
        assertEquals(CooldownScope.ROUTE, rateLimit.cooldownScope)
        assertEquals(95_000L, rateLimit.cooldownMs)

        val notFound = classifyRoutingFailure(httpStatus = 404)
        assertEquals(FailureClass.NOT_FOUND_OR_DEPRECATED, notFound.failureClass)
        assertEquals(CooldownScope.ROUTE, notFound.cooldownScope)

        val badReq = classifyRoutingFailure(httpStatus = 422)
        assertEquals(FailureClass.BAD_REQUEST_OR_CAPABILITY, badReq.failureClass)
        assertEquals(CooldownScope.ROUTE, badReq.cooldownScope)

        val timeout = classifyRoutingFailure(error = SocketTimeoutException("read timed out"))
        assertEquals(FailureClass.TIMEOUT, timeout.failureClass)
        assertEquals(CooldownScope.ROUTE, timeout.cooldownScope)

        val server = classifyRoutingFailure(httpStatus = 503)
        assertEquals(FailureClass.SERVER_ERROR, server.failureClass)
        assertEquals(CooldownScope.ROUTE, server.cooldownScope)

        val network = classifyRoutingFailure(error = IOException("reset by peer"))
        assertEquals(FailureClass.NETWORK, network.failureClass)
        assertEquals(CooldownScope.ROUTE, network.cooldownScope)

        val empty = classifyRoutingFailure(semanticFailure = FailureClass.EMPTY_OUTPUT)
        assertEquals(FailureClass.EMPTY_OUTPUT, empty.failureClass)
        assertEquals(CooldownScope.ROUTE, empty.cooldownScope)
    }

    @Test
    fun successWithQuotaHeadersUpdatesQuotaStateAndActualModel() {
        val now = 500_000L
        val cred = provider.resolvedCredentials().single()
        val route = FreeRoute(cred.provider, model, credentialId = cred.credentialId)
        val meta = ProviderResponseMetadata(
            httpStatus = 200,
            actualModel = "qwen/qwen3-32b:free",
            rateLimit = RateLimitInfo(
                remainingRequests = 14,
                limitRequests = 50,
                resetRequestsMs = 30_000L,
                remainingTokens = 12_000,
                limitTokens = 60_000,
                resetTokensMs = 60_000L,
            ),
        )

        val updated = baseSettings().recordRouteObservation(
            route,
            RouteObservation(succeeded = true, durationMs = 120, responseMetadata = meta),
            now = now,
        )

        val quota = updated.routeQuotaState(cred.provider, model)
        assertNotNull(quota)
        assertEquals(14L, quota!!.remainingRequests)
        assertEquals(50L, quota.limitRequests)
        assertEquals(now + 30_000L, quota.resetRequestsAtMs)
        assertEquals(12_000L, quota.remainingTokens)
        assertEquals(60_000L, quota.limitTokens)
        assertEquals(now + 60_000L, quota.resetTokensAtMs)
        assertNull(quota.retryAfterUntilMs)

        val health = updated.routeHealth(cred.provider, model)!!
        assertEquals("qwen/qwen3-32b:free", health.lastActualModel)
        assertEquals(CooldownScope.NONE, health.lastCooldownScope)
        assertNull(health.lastFailureClass)

        val encoded = Json.encodeToString(updated.freeRouter)
        assertFalse(encoded.contains("sk-fake-secret-key-alpha"))
    }

    @Test
    fun http429RespectsRetryAfterAndBlocksRouteUntilExpiry() {
        val now = 1_000_000L
        val cred = provider.resolvedCredentials().single()
        val route = FreeRoute(cred.provider, model, credentialId = cred.credentialId)
        val meta = ProviderResponseMetadata(
            httpStatus = 429,
            rateLimit = RateLimitInfo(remainingRequests = 0, limitRequests = 50, retryAfterMs = 180_000L),
        )

        val limited = baseSettings().recordRouteObservation(
            route,
            RouteObservation(succeeded = false, durationMs = 40, httpStatus = 429, retryAfterMs = 180_000L, responseMetadata = meta),
            now = now,
        )

        assertEquals(now + 180_000L, limited.effectiveRouteCooldownUntil(cred.provider, model))
        assertEquals(FailureClass.RATE_LIMIT, limited.routeHealth(cred.provider, model)?.lastFailureClass)
        assertTrue(limited.automaticRoutes("oi", now = now + 179_999L).isEmpty())
        assertEquals(1, limited.automaticRoutes("oi", now = now + 180_000L).size)
    }

    @Test
    fun credentialScopedFailureIsolatesOnlyTheFailingCredentialInMultiKeyProvider() {
        val now = 2_000_000L
        val multiKeyProvider = provider.copy(apiKey = "sk-key-one\nsk-key-two")
        val creds = multiKeyProvider.resolvedCredentials()
        assertEquals(2, creds.size)
        val settings = baseSettings(multiKeyProvider)

        val failedRoute = FreeRoute(creds[0].provider, model, credentialId = creds[0].credentialId)
        val updated = settings.recordRouteObservation(
            failedRoute,
            RouteObservation(succeeded = false, durationMs = 30, httpStatus = 401),
            now = now,
        )

        assertTrue(updated.isCredentialInCooldown(creds[0].provider, now + 1_000L))
        assertFalse(updated.isCredentialInCooldown(creds[1].provider, now + 1_000L))
        val available = updated.automaticRoutes("oi", now = now + 1_000L)
        assertEquals(listOf(creds[1].credentialId), available.map { it.credentialId })

        val encoded = Json.encodeToString(updated.freeRouter)
        assertFalse(encoded.contains("sk-key-one"))
        assertFalse(encoded.contains("sk-key-two"))
    }

    @Test
    fun freeRoutingProviderPropagatesStreamMetadataAndActualModelWithoutTreatingMetadataAsEmittedOutput() = runBlocking {
        val cred = provider.resolvedCredentials().single()
        val first = FreeRoute(cred.provider, model, credentialId = cred.credentialId)
        val secondModel = Model(modelId = "backup/model", chatSupported = true)
        val secondProvider = ProviderSetting.OpenAI(name = "Backup", baseUrl = "https://backup.test/v1", apiKey = "sk-backup", models = listOf(secondModel))
        val secondCred = secondProvider.resolvedCredentials().single()
        val second = FreeRoute(secondCred.provider, secondModel, credentialId = secondCred.credentialId)

        val observed = mutableListOf<Pair<FreeRoute, RouteObservation>>()
        val router = FreeRoutingProvider(
            resolve = { setting ->
                object : Provider<ProviderSetting> {
                    override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                    override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) =
                        TextGenerationResult("id", "actual-gen", UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("ok"))))
                    override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams) = flow {
                        if (setting.id == first.provider.id) {
                            // Emit metadata chunk first, then fail before any real output -> failover must still succeed!
                            emit(StreamChunk.ResponseMetadata(ProviderResponseMetadata(httpStatus = 200)))
                            throw ProviderHttpException(
                                429,
                                45_000L,
                                ProviderResponseMetadata(httpStatus = 429, rateLimit = RateLimitInfo(remainingRequests = 0, retryAfterMs = 45_000L)),
                            )
                        } else {
                            emit(StreamChunk.ResponseMetadata(ProviderResponseMetadata(httpStatus = 200, rateLimit = RateLimitInfo(remainingRequests = 9, limitRequests = 10))))
                            emit(StreamChunk.TextDelta("t1", "ok"))
                            emit(StreamChunk.Finish(finishReason = "stop", model = "backup/actual-v2"))
                        }
                    }
                }
            },
            candidates = listOf(first, second),
            status = MutableStateFlow(null),
            observe = { r, o -> observed += r to o },
        )

        val chunks = router.streamText(first.provider, emptyList(), TextGenerationParams(model)).toList()
        assertEquals(second.model.id, router.activeModelId)
        assertTrue(chunks.any { it is StreamChunk.TextDelta && it.text == "ok" })
        assertEquals(2, observed.size)
        assertEquals(FailureClass.RATE_LIMIT, observed[0].second.failureClass)
        assertEquals(45_000L, observed[0].second.retryAfterMs)
        assertTrue(observed[1].second.succeeded)
        assertEquals(9L, observed[1].second.responseMetadata?.rateLimit?.remainingRequests)
        assertEquals("backup/actual-v2", observed[1].second.actualModel)
    }
}
