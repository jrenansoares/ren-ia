package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.normalized
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelPricing
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderHttpException
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Fatia A (cobrança/consentimento): achados 1, 3, 12 do Antigravity + 429
 * do achado 8. Migração nunca concede confiança de chat nem religa o
 * roteador; preço desconhecido só entra no automático com confiança de
 * origem do usuário; fallback manual não fura a política de custo.
 */
class FatiaACobrancaTest {
    private val now = 1_000_000L

    private fun model(id: String, pricing: ModelPricing? = null) = Model(
        modelId = id,
        displayName = id,
        chatSupported = true,
        contextLength = 65_536,
        maxOutputTokens = 8_192,
        pricing = pricing,
        abilities = listOf(ModelAbility.TOOL),
    )

    private fun groq(models: List<Model>, apiKey: String = "key-1") = ProviderSetting.OpenAI(
        name = "Groq",
        baseUrl = "https://api.groq.com/openai/v1",
        apiKey = apiKey,
        enabled = true,
        models = models,
    )

    // ---- 1. Migração não concede chat nem religa roteador desligado ----

    @Test
    fun migrationGrantsNoChatTrustAndKeepsRouterOff() {
        val unknown = model("llama-3.3-70b-versatile")
        val provider = groq(listOf(unknown))
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(
                enabled = false,
                automaticManagement = false,
                selectionMode = ModelSelectionMode.PREFERRED,
            ),
        ).normalized()

        assertFalse(settings.hasChatTrust(provider))
        assertFalse(settings.hasProgrammingTrust(provider))
        assertFalse(settings.freeRouter.enabled)
        assertFalse(settings.freeRouter.automaticManagement)
        assertEquals(ModelSelectionMode.PREFERRED, settings.freeRouter.selectionMode)
        assertTrue(settings.freeRouter.providerTrustMigrationDone)
        // Usuário configurado é avisado para confirmar confiança ele mesmo.
        assertTrue(settings.freeRouter.providerTrustNoticePending)
        assertTrue(
            settings.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now))
                .eligible.none { it.model.id == unknown.id },
        )
    }

    @Test
    fun migrationProgrammingOnlyFromBroadLegacyConsent() {
        val coder = model("qwen3-coder-480b")
        val provider = groq(listOf(coder))
        val credential = provider.resolvedCredentials().single()

        fun migratedWith(consent: RouteConsent) = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(routeConsents = listOf(consent)),
        ).normalized()

        // Consentimento de um modelo só não escala para o provedor inteiro.
        val singleModel = migratedWith(
            RouteConsent(
                providerId = provider.id,
                credentialId = credential.credentialId,
                modelId = coder.id,
                modelTextId = coder.modelId,
                scopes = setOf(ConsentScope.PROGRAMMING),
                includeFutureModels = true,
            ),
        )
        assertFalse(singleModel.hasProgrammingTrust(provider))
        assertFalse(singleModel.hasChatTrust(provider))

        // Sem includeFutureModels também não é concessão ampla.
        val notFuture = migratedWith(
            RouteConsent(
                providerId = provider.id,
                credentialId = credential.credentialId,
                modelId = null,
                scopes = setOf(ConsentScope.PROGRAMMING),
                includeFutureModels = false,
            ),
        )
        assertFalse(notFuture.hasProgrammingTrust(provider))

        // Concessão ampla explícita é preservada — e só ela, sem chat junto.
        val broad = migratedWith(
            RouteConsent(
                providerId = provider.id,
                credentialId = credential.credentialId,
                modelId = null,
                scopes = setOf(ConsentScope.PROGRAMMING),
                includeFutureModels = true,
            ),
        )
        assertTrue(broad.hasProgrammingTrust(provider))
        assertFalse(broad.hasChatTrust(provider))
        assertTrue(broad.freeRouter.routeConsents.isEmpty())
    }

    // ---- 2. pricing null só com confiança de origem do usuário ----

    @Test
    fun unknownPricingNeedsUserOriginTrustNotMigrationTrust() {
        val unknown = model("llama-3.3-70b-versatile")
        val provider = groq(listOf(unknown))
        val base = Settings(providers = listOf(provider))

        // Confiança concedida por migração (instalações já migradas) não
        // autoriza custo desconhecido no automático.
        val migrationTrusted = base.withProviderTrust(
            provider, chat = true, source = ProviderTrustSource.MIGRATION, now = now,
        )
        assertTrue(
            migrationTrusted.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now))
                .eligible.isEmpty(),
        )
        assertEquals(
            CostState.PAID_OR_UNKNOWN_BLOCKED,
            migrationTrusted.costState(provider, unknown),
        )
        assertFalse(migrationTrusted.isCostPolicyAllowed(provider, unknown))

        val userTrusted = base.withProviderTrust(
            provider, chat = true, source = ProviderTrustSource.USER, now = now,
        )
        assertEquals(
            listOf(unknown.id),
            userTrusted.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now))
                .eligible.map { it.model.id },
        )
        assertTrue(userTrusted.isCostPolicyAllowed(provider, unknown))
    }

    // ---- 3. Probe de boot aguarda o aviso de migração ----

    @Test
    fun bootProbeWaitsForMigrationNotice() = runBlocking {
        val unknown = model("llama-3.3-70b-versatile")
        val provider = groq(listOf(unknown))
        var current = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(providerTrustNoticePending = true),
        ).withProviderTrust(provider, chat = true, now = now)
        val repo = object : ProbeSettingsRepository {
            override suspend fun read(): Settings = current
            override suspend fun update(transform: (Settings) -> Settings) {
                current = transform(current)
            }
        }
        val calls = AtomicInteger(0)
        val fake = object : Provider<ProviderSetting> {
            override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
            override suspend fun generateText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ) = error("stream only")

            override suspend fun streamText(
                providerSetting: ProviderSetting,
                messages: List<UIMessage>,
                params: TextGenerationParams,
            ) = flow {
                calls.incrementAndGet()
                emit(StreamChunk.TextDelta("t", "OK"))
                emit(StreamChunk.Finish(finishReason = "stop"))
            }
        }
        val scheduler = ProbeScheduler(
            settingsRepo = repo,
            probe = ModelProbe({ fake }, now = { now }),
            limiter = InferenceActivityLimiter(now = { now }),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            now = { now },
        )
        val credential = provider.resolvedCredentials().single()
        scheduler.enqueue(
            ProbeTask(
                providerId = provider.id,
                credentialId = credential.credentialId,
                modelId = unknown.id,
                expectedFingerprint = modelCheckFingerprint(credential.provider, unknown),
                priority = ProbePriority.STEADY_STATE,
                includeToolProbe = false,
            ),
        )

        val waiting = scheduler.drainOnce()
        assertEquals(0, calls.get())
        assertEquals(0, waiting.executed)
        // Aguarda na fila; não é descartado.
        assertEquals(1, scheduler.pendingCount())

        // Aviso visto/dispensado: o mesmo probe roda.
        current = current.copy(
            freeRouter = current.freeRouter.copy(providerTrustNoticePending = false),
        )
        val after = scheduler.drainOnce()
        assertEquals(1, after.executed)
        assertTrue(calls.get() >= 1)
        assertEquals(0, scheduler.pendingCount())
    }

    // ---- 4. Fallback manual não fura allowed (preço positivo fora) ----

    @Test
    fun paidManualFallbackNeverRunsInAutomaticPool() = runBlocking {
        fun route(name: String, modelId: String, manual: Boolean): FreeRoute {
            val routeModel = Model(
                modelId = modelId,
                displayName = modelId,
                chatSupported = true,
                pricing = if (manual) {
                    ModelPricing(prompt = "0.001", completion = "0.002")
                } else {
                    null
                },
            )
            val provider = ProviderSetting.OpenAI(
                name = name,
                baseUrl = "https://${name.lowercase()}.test/v1",
                apiKey = "key-1",
                models = listOf(routeModel),
            )
            return FreeRoute(
                provider = provider,
                model = routeModel,
                credentialId = "cred-$name",
                selectionReason = if (manual) {
                    AutoSelectionReason.MANUAL_FALLBACK
                } else {
                    AutoSelectionReason.BEST_AVAILABLE
                },
                contextTier = if (manual) 3 else 0,
                isManualFallback = manual,
            )
        }
        val auto = route("AutoA", "auto-1", manual = false)
        val manual = route("Manual", "manual-paid", manual = true)
        val attempted = mutableListOf<String>()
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
                        if (params.model.modelId == "manual-paid") {
                            emit(StreamChunk.TextDelta("t", "manual ok"))
                            emit(StreamChunk.Finish(finishReason = "stop"))
                        } else {
                            throw ProviderHttpException(429, retryAfterMs = 60_000)
                        }
                    }
                }
            },
            candidates = listOf(auto, manual),
            status = MutableStateFlow(null),
        )
        try {
            router.streamText(
                auto.provider,
                listOf(UIMessage.user("hi")),
                TextGenerationParams(auto.model),
            ).toList()
            fail("paid manual fallback must not rescue the automatic pool")
        } catch (_: Exception) {
            // Esperado: pool esgota sem tocar no modelo pago.
        }
        assertEquals(listOf("auto-1"), attempted)
    }

    @Test
    fun manualFallbackNeedsConfirmedFreeOrCurrentTrustAndNotExcluded() {
        val unknown = model("llama-3.3-70b-versatile")
        val provider = groq(listOf(unknown))
        val credentialId = provider.resolvedCredentials().single().credentialId
        val untrusted = Settings(providers = listOf(provider))
        // Sem confiança vigente e sem preço zero confirmado: sem fallback.
        assertFalse(untrusted.isManualFallbackAllowed(provider, credentialId, unknown))

        val trusted = untrusted.withProviderTrust(provider, chat = true, now = now)
        assertTrue(trusted.isManualFallbackAllowed(provider, credentialId, unknown))

        // Revogar a confiança desarma o fallback.
        val revoked = trusted.revokeProviderTrust(provider, chat = true)
        assertFalse(revoked.isManualFallbackAllowed(provider, credentialId, unknown))

        // Excluído pelo usuário nunca volta como fallback.
        val excluded = trusted.copy(
            freeRouter = trusted.freeRouter.copy(excludedModelIds = listOf(unknown.id)),
        )
        assertFalse(excluded.isManualFallbackAllowed(provider, credentialId, unknown))

        // Confiança só de migração não autoriza fallback de custo desconhecido.
        val migrationTrusted = untrusted.withProviderTrust(
            provider, chat = true, source = ProviderTrustSource.MIGRATION, now = now,
        )
        assertFalse(migrationTrusted.isManualFallbackAllowed(provider, credentialId, unknown))

        // Confirmado grátis entra sem confiança.
        val free = model("free-model:free", ModelPricing(prompt = "0", completion = "0"))
        val openRouter = ProviderSetting.OpenAI(
            name = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            apiKey = "key-1",
            enabled = true,
            models = listOf(free),
        )
        val freeSettings = Settings(providers = listOf(openRouter))
        assertTrue(
            freeSettings.isManualFallbackAllowed(
                openRouter,
                openRouter.resolvedCredentials().single().credentialId,
                free,
            ),
        )
    }

    // ---- 5. Tocar modelo específico fixa (PINNED), UI não diz Automático ----

    @Test
    fun pickingSpecificModelPinsSelection() {
        val automatic = Settings(
            freeRouter = FreeRouterSettings(
                enabled = true,
                automaticManagement = true,
                selectionMode = ModelSelectionMode.AUTO,
            ),
        )
        assertTrue(automatic.isAutomaticModeSelected())

        val pinned = automatic.withPinnedModelSelection()
        assertEquals(ModelSelectionMode.PINNED, pinned.freeRouter.selectionMode)
        assertFalse(pinned.isAutomaticModeSelected())
        // Fixar não desliga o roteador nem mexe na gestão automática.
        assertTrue(pinned.freeRouter.enabled)
        assertTrue(pinned.freeRouter.automaticManagement)
    }

    // ---- 6. Confiança órfã some ao rotacionar a chave ----

    @Test
    fun orphanTrustIsPrunedOnKeyRotationAndNeverResurrects() {
        val unknown = model("llama-3.3-70b-versatile")
        val original = groq(listOf(unknown), apiKey = "key-1")
        val trusted = Settings(providers = listOf(original))
            .withProviderTrust(original, chat = true, programming = true, now = now)
        assertTrue(trusted.hasChatTrust(original))

        // Rotacionou: o registro da credencial que não existe mais some.
        val rotated = groq(listOf(unknown), apiKey = "key-2").copy(id = original.id)
        val afterRotation = trusted.copy(providers = listOf(rotated)).normalized()
        assertTrue(
            afterRotation.freeRouter.providerTrusts.none { it.providerId == original.id },
        )
        assertFalse(afterRotation.hasChatTrust(rotated))

        // Voltar a chave antiga não ressuscita sem nova escolha.
        val backToOld = afterRotation.copy(providers = listOf(original)).normalized()
        assertFalse(backToOld.hasChatTrust(original))
        assertFalse(backToOld.hasProgrammingTrust(original))

        // O caminho de salvar (applyChatTrustChoice) também limpa o órfão,
        // mesmo salvando a chave nova sem marcar confiança.
        val savedUnchecked = trusted.copy(providers = listOf(rotated))
            .applyChatTrustChoice(
                rotated, savedKey = "key-1", typedKey = "key-2",
                currentlyTrusted = true, trustChecked = false,
            )
        assertTrue(
            savedUnchecked.freeRouter.providerTrusts.none { it.providerId == original.id },
        )
        val readded = savedUnchecked.copy(providers = listOf(original))
        assertFalse(readded.hasChatTrust(original))
    }

    // ---- 7. 429 fica no escopo da rota, não da credencial ----

    @Test
    fun rateLimitCooldownStaysRouteScoped() {
        val first = model("model-1")
        val second = model("model-2")
        val provider = groq(listOf(first, second))
        val credential = provider.resolvedCredentials().single()
        val settings = Settings(providers = listOf(provider))
        val route = FreeRoute(
            provider = credential.provider,
            model = first,
            credentialId = credential.credentialId,
        )

        val after429 = settings.recordRouteObservation(
            route,
            RouteObservation(
                succeeded = false,
                durationMs = 100L,
                httpStatus = 429,
                retryAfterMs = 60_000L,
            ),
            now = now,
        )
        // Rota que tomou 429 entra em cooldown...
        assertTrue(after429.effectiveRouteCooldownUntil(credential.provider, first) > now)
        // ...mas a credencial inteira não: o modelo irmão continua livre.
        assertFalse(after429.isCredentialInCooldown(credential.provider, now))
        assertEquals(0L, after429.effectiveRouteCooldownUntil(credential.provider, second))
        assertTrue(
            after429.freeRouter.quotaStates.none {
                it.providerId == provider.id && it.modelId == null && it.cooldownUntil > now
            },
        )

        // Escopo credencial explícito continua valendo.
        val explicit = settings.recordRouteObservation(
            route,
            RouteObservation(
                succeeded = false,
                durationMs = 100L,
                httpStatus = 429,
                retryAfterMs = 60_000L,
                failureClass = FailureClass.RATE_LIMIT,
                cooldownScope = CooldownScope.CREDENTIAL,
            ),
            now = now,
        )
        assertTrue(explicit.isCredentialInCooldown(credential.provider, now))
    }
}
