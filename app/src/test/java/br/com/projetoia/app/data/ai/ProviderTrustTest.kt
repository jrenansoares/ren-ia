package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.normalized
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelPricing
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Modelos v2: provider trust replaces per-model consent/test/approval gates. */
class ProviderTrustTest {
    private fun model(
        id: String,
        pricing: ModelPricing? = null,
        contextLength: Int? = 65_536,
        maxOutputTokens: Int? = 8_192,
    ) = Model(
        modelId = id,
        displayName = id,
        chatSupported = true,
        contextLength = contextLength,
        maxOutputTokens = maxOutputTokens,
        pricing = pricing,
        abilities = listOf(ModelAbility.TOOL),
    )

    private fun provider(
        name: String = "Groq",
        baseUrl: String = "https://api.groq.com/openai/v1",
        apiKey: String = "key-1",
        models: List<Model>,
    ) = ProviderSetting.OpenAI(
        name = name,
        baseUrl = baseUrl,
        apiKey = apiKey,
        enabled = true,
        models = models,
    )

    private fun openRouter(models: List<Model>) = provider(
        name = "OpenRouter",
        baseUrl = "https://openrouter.ai/api/v1",
        models = models,
    )

    private val zeroPrice = ModelPricing(prompt = "0", completion = "0")
    private val now = 1_000_000L

    @Test
    fun confirmedFreeEntersPoolWithoutTrustApprovalOrCheck() {
        val free = model("free-model:free", zeroPrice)
        val settings = Settings(providers = listOf(openRouter(listOf(free))))

        val report = settings.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now))

        assertEquals(listOf(free.id), report.eligible.map { it.model.id })
    }

    @Test
    fun unknownCostNeedsProviderTrustNotPerModelConsent() {
        val unknown = model("llama-3.3-70b-versatile")
        val groq = provider(models = listOf(unknown))
        val untrusted = Settings(providers = listOf(groq))

        val blocked = untrusted.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now))
        assertTrue(blocked.eligible.isEmpty())
        assertEquals(RouteBlockReason.UNKNOWN_COST_NOT_AUTHORIZED, blocked.blocked.single().reason)

        // One provider confirmation covers current and future catalog models.
        val trusted = untrusted.withProviderTrust(groq, chat = true, now = now)
        val future = model("future-model")
        val withFuture = trusted.copy(
            providers = listOf(groq.copy(models = listOf(unknown, future))),
        )
        val report = withFuture.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now))
        assertEquals(setOf(unknown.id, future.id), report.eligible.map { it.model.id }.toSet())
        assertFalse(trusted.hasProgrammingTrust(groq))
    }

    @Test
    fun paidOrUnreadablePriceNeverEntersEvenWithTrust() {
        val paid = model("paid", ModelPricing(prompt = "0.001", completion = "0.002"))
        val unreadable = model("unreadable", ModelPricing(prompt = "0", completion = "variable"))
        val groq = provider(models = listOf(paid, unreadable))
        val settings = Settings(providers = listOf(groq)).withProviderTrust(groq, chat = true, now = now)

        val report = settings.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now))

        assertTrue(report.eligible.isEmpty())
        assertTrue(report.blocked.all { it.reason == RouteBlockReason.PAID_OR_UNREADABLE_PRICE })
    }

    @Test
    fun trustIsBoundToCredentialAndRevocable() {
        val unknown = model("llama-3.3-70b-versatile")
        val groq = provider(models = listOf(unknown))
        val trusted = Settings(providers = listOf(groq)).withProviderTrust(groq, chat = true, now = now)

        val rotated = groq.copy(apiKey = "key-2")
        val afterRotation = trusted.copy(providers = listOf(rotated))
        assertFalse(afterRotation.hasChatTrust(rotated))
        assertTrue(
            afterRotation.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now)).eligible.isEmpty(),
        )

        val revoked = trusted.revokeProviderTrust(groq, chat = true)
        assertFalse(revoked.hasChatTrust(groq))
        assertTrue(revoked.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now)).eligible.isEmpty())
    }

    @Test
    fun trustCheckboxOnlyCarriesOverForTheExactSavedKey() {
        // Same key: shows current trust, so re-saving never revokes silently.
        assertTrue(trustCheckboxOnKeyChange("key-1", "key-1", currentlyTrusted = true))
        assertFalse(trustCheckboxOnKeyChange("key-1", "key-1", currentlyTrusted = false))
        // Different key: starts unchecked, needs its own confirmation.
        assertFalse(trustCheckboxOnKeyChange("key-1", "key-2", currentlyTrusted = true))
        assertFalse(trustCheckboxOnKeyChange("key-1", "", currentlyTrusted = true))
        // New provider: nothing saved, nothing trusted.
        assertFalse(trustCheckboxOnKeyChange(null, "key-1", currentlyTrusted = false))
    }

    @Test
    fun savingKeyAppliesTrustChoiceToSavedCredentialOnly() {
        val groq = provider(models = listOf(model("llama-3.3-70b-versatile")))
        val trusted = Settings(providers = listOf(groq))
            .withProviderTrust(groq, chat = true, programming = true, now = now)

        // Unchanged trusted key, checkbox still checked: no-op.
        val resaved = trusted.applyChatTrustChoice(
            groq, savedKey = "key-1", typedKey = "key-1",
            currentlyTrusted = true, trustChecked = true,
        )
        assertEquals(trusted.freeRouter, resaved.freeRouter)

        // Explicit uncheck of the same key revokes chat, keeps programming.
        val unchecked = trusted.applyChatTrustChoice(
            groq, savedKey = "key-1", typedKey = "key-1",
            currentlyTrusted = true, trustChecked = false,
        )
        assertFalse(unchecked.hasChatTrust(groq))
        assertTrue(unchecked.hasProgrammingTrust(groq))

        // Different key saved unchecked: no trust for it, and the old
        // credential's orphaned record is dropped so re-adding the old
        // key later cannot resurrect trust without a fresh choice.
        val rotated = groq.copy(apiKey = "key-2")
        val rotatedSettings = trusted.copy(providers = listOf(rotated))
        val savedUnchecked = rotatedSettings.applyChatTrustChoice(
            rotated, savedKey = "key-1", typedKey = "key-2",
            currentlyTrusted = true, trustChecked = false,
        )
        assertFalse(savedUnchecked.hasChatTrust(rotated))
        assertFalse(savedUnchecked.hasChatTrust(groq))

        // Different key saved checked: trust granted to the new credential.
        val savedChecked = rotatedSettings.applyChatTrustChoice(
            rotated, savedKey = "key-1", typedKey = "key-2",
            currentlyTrusted = true, trustChecked = true,
        )
        assertTrue(savedChecked.hasChatTrust(rotated))

        // Re-adding a previously trusted key unchecked must not resurrect
        // its old trust record.
        val readdedUnchecked = trusted.applyChatTrustChoice(
            groq, savedKey = "key-2", typedKey = "key-1",
            currentlyTrusted = false, trustChecked = false,
        )
        assertFalse(readdedUnchecked.hasChatTrust(groq))
    }

    @Test
    fun excludedModelStaysOutAndCooldownRemovesFromPool() {
        val unknown = model("llama-3.3-70b-versatile")
        val groq = provider(models = listOf(unknown))
        val credential = groq.resolvedCredentials().single()
        val excluded = Settings(
            providers = listOf(groq),
            freeRouter = FreeRouterSettings(excludedModelIds = listOf(unknown.id)),
        ).withProviderTrust(groq, chat = true, now = now)
        assertEquals(
            RouteBlockReason.EXCLUDED_BY_USER,
            excluded.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now)).blocked.single().reason,
        )

        val cooling = Settings(
            providers = listOf(groq),
            freeRouter = FreeRouterSettings(
                routeHealth = listOf(
                    ModelRouteHealth(
                        providerId = groq.id,
                        modelId = unknown.id,
                        fingerprint = modelCheckFingerprint(credential.provider, unknown),
                        cooldownUntil = now + 60_000L,
                        credentialId = credential.credentialId,
                    ),
                ),
            ),
        ).withProviderTrust(groq, chat = true, now = now)
        assertTrue(cooling.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now)).eligible.isEmpty())
        // Heals on its own once the cooldown passes: no re-authorization.
        assertEquals(
            1,
            cooling.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now + 61_000L)).eligible.size,
        )
    }

    @Test
    fun migrationGrantsNoChatTrustAndNoticesOnce() {
        val unknown = model("llama-3.3-70b-versatile")
        val groq = provider(models = listOf(unknown))
        val settings = Settings(
            providers = listOf(groq),
            freeRouter = FreeRouterSettings(
                enabled = false,
                automaticManagement = false,
                selectionMode = ModelSelectionMode.PREFERRED,
            ),
        ).normalized()

        // Migration grants nothing and never turns a stored-off router on;
        // the user confirms trust themselves after the one-time notice.
        assertFalse(settings.hasChatTrust(groq))
        assertFalse(settings.hasProgrammingTrust(groq))
        assertFalse(settings.freeRouter.enabled)
        assertFalse(settings.freeRouter.automaticManagement)
        assertEquals(ModelSelectionMode.PREFERRED, settings.freeRouter.selectionMode)
        assertTrue(settings.freeRouter.providerTrustNoticePending)
        assertTrue(settings.freeRouter.providerTrustMigrationDone)
        assertTrue(
            settings.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now))
                .eligible.none { it.model.id == unknown.id },
        )

        // Normalization never grants later either.
        val again = settings.normalized()
        assertFalse(again.hasChatTrust(groq))
    }

    @Test
    fun migrationPreservesProgrammingOnlyFromBroadGrantAndKeepsPin() {
        val unknown = model("llama-3.3-70b-versatile")
        val groq = provider(models = listOf(unknown))
        val credential = groq.resolvedCredentials().single()
        fun migrated(consent: RouteConsent) = Settings(
            providers = listOf(groq),
            freeRouter = FreeRouterSettings(
                selectionMode = ModelSelectionMode.PINNED,
                routeConsents = listOf(consent),
            ),
        ).normalized()

        // A single-model Programming consent does not scale to the provider.
        val singleModel = migrated(
            RouteConsent(
                providerId = groq.id,
                credentialId = credential.credentialId,
                modelId = unknown.id,
                modelTextId = unknown.modelId,
                scopes = setOf(ConsentScope.PROGRAMMING),
            ),
        )
        assertFalse(singleModel.hasProgrammingTrust(groq))
        assertEquals(ModelSelectionMode.PINNED, singleModel.freeRouter.selectionMode)
        assertTrue(singleModel.freeRouter.routeConsents.isEmpty())

        // Only the explicit provider-wide grant is preserved, without chat.
        val broad = migrated(
            RouteConsent(
                providerId = groq.id,
                credentialId = credential.credentialId,
                modelId = null,
                scopes = setOf(ConsentScope.PROGRAMMING),
                includeFutureModels = true,
            ),
        )
        assertTrue(broad.hasProgrammingTrust(groq))
        assertFalse(broad.hasChatTrust(groq))
        assertEquals(ModelSelectionMode.PINNED, broad.freeRouter.selectionMode)
    }

    @Test
    fun programmingNeedsOwnTrustAndKeepsTechnicalGates() {
        val coder = model("qwen3-coder-480b")
        val groq = provider(models = listOf(coder))
        val credential = groq.resolvedCredentials().single()
        fun withAgentCheck(settings: Settings) = settings.recordModelCheck(
            ModelCheck(
                providerId = groq.id,
                modelId = coder.id,
                fingerprint = modelCheckFingerprint(credential.provider, coder),
                checkedAt = now,
                durationMs = 100L,
                status = ModelCheckStatus.OK,
                toolsVerified = true,
                credentialId = credential.credentialId,
                toolLevel = ToolCapabilityLevel.AGENT,
                toolVerifiedAt = now,
            ),
        )

        val chatOnly = withAgentCheck(
            Settings(providers = listOf(groq)).withProviderTrust(groq, chat = true, now = now),
        )
        assertTrue(chatOnly.programmingRoutes(now = now).isEmpty())
        assertEquals(
            RouteBlockReason.MISSING_CONSENT,
            chatOnly.evaluateProgrammingRouteBlockReason(
                groq, credential, coder, ProgrammingRankingRequest(now = now),
            ),
        )

        val programmingTrusted = withAgentCheck(
            Settings(providers = listOf(groq))
                .withProviderTrust(groq, programming = true, now = now),
        )
        assertEquals(1, programmingTrusted.programmingRoutes(now = now).size)
    }

    @Test
    fun automaticChatModeTurnsRouterOnInAutoAndPreservesTrust() {
        val now = 60_000_000L
        val groq = provider(models = listOf(model("llama-3.3-70b-versatile")))
        val pinned = Settings(providers = listOf(groq))
            .withProviderTrust(groq, chat = true, now = now)
            .let { it.copy(freeRouter = it.freeRouter.copy(enabled = false, selectionMode = ModelSelectionMode.PINNED)) }

        val automatic = pinned.withAutomaticChatMode()

        assertTrue(automatic.freeRouter.enabled)
        assertEquals(ModelSelectionMode.AUTO, automatic.freeRouter.selectionMode)
        assertTrue(automatic.hasChatTrust(groq))
        assertEquals(1, automatic.rankChatRoutes(ChatRankingRequest(now = now)).ranked.size)
    }
}
