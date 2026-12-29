package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.normalized
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelPricing
import me.rerere.ai.provider.OAuthCredential
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase0RouteIdentityTest {
    private val model = Model(modelId = "test-model", chatSupported = true, contextLength = 65_536)
    private val provider = ProviderSetting.OpenAI(
        name = "Test",
        baseUrl = "https://example.test/v1",
        apiKey = "fake-key-one, fake-key-two",
        models = listOf(model),
    )

    @Test
    fun multipleKeysBecomeSeparateLogicalCredentials() {
        val credentials = provider.resolvedCredentials()
        assertEquals(2, credentials.size)
        assertNotEquals(credentials[0].credentialId, credentials[1].credentialId)
        assertEquals("fake-key-one", (credentials[0].provider as ProviderSetting.OpenAI).apiKey)
        assertEquals("fake-key-two", (credentials[1].provider as ProviderSetting.OpenAI).apiKey)
        assertFalse(credentials[0].credentialId.contains("fake-key-one"))
    }

    @Test
    fun renamingDoesNotInvalidateButKeyOrEndpointChangeDoes() {
        val renamed = provider.copy(name = "Renamed")
        val renamedModel = model.copy(displayName = "New name", contextLength = 999)
        assertEquals(
            provider.resolvedCredentials().map { it.credentialId },
            renamed.resolvedCredentials().map { it.credentialId },
        )
        assertEquals(modelCheckFingerprint(provider, model), modelCheckFingerprint(renamed, renamedModel))
        assertEquals(providerConnectionFingerprint(provider), providerConnectionFingerprint(renamed))

        val newKey = provider.copy(apiKey = "fake-key-three, fake-key-two")
        assertNotEquals(
            provider.resolvedCredentials()[0].credentialId,
            newKey.resolvedCredentials()[0].credentialId,
        )
        val newEndpoint = provider.copy(baseUrl = "https://other.test/v1")
        assertNotEquals(
            provider.resolvedCredentials()[0].credentialId,
            newEndpoint.resolvedCredentials()[0].credentialId,
        )
    }

    @Test
    fun healthAndChecksBelongToOneCredential() {
        val single = provider.copy(apiKey = "fake-key-one")
        // Provider trust is per credential: granting only the first
        // credential must not let the second key route on its check.
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(enabled = true),
        ).withProviderTrustForCredentials(
            provider,
            setOf(provider.resolvedCredentials()[0].credentialId),
            chat = true,
        )
            .recordModelCheck(
                ModelCheck(
                    provider.id, model.id, modelCheckFingerprint(single, model),
                    1L, 1L, ModelCheckStatus.OK,
                    credentialId = provider.resolvedCredentials()[0].credentialId,
                ),
            )
        val routes = settings.automaticRoutes("")
        assertEquals(1, routes.size)
        assertEquals(provider.resolvedCredentials()[0].credentialId, routes.single().credentialId)
        assertEquals("fake-key-one", (routes.single().provider as ProviderSetting.OpenAI).apiKey)
    }

    @Test
    fun legacyConsentMigratesToMigrationChatTrustOnly() {
        val single = provider.copy(apiKey = "fake-key-one")
        val legacy = Settings(
            providers = listOf(single),
            freeRouter = FreeRouterSettings(
                providerAuthorizations = listOf(
                    ProviderRoutingAuthorization(single.id, legacyProviderConnectionFingerprint(single)),
                ),
            ),
        ).normalized()
        assertTrue(legacy.freeRouter.providerAuthorizations.isEmpty())
        // Preserved only as migration-source chat trust: never user trust,
        // never Programming, and unknown-price models (existing or future)
        // stay out of Automatic until the user confirms trust themselves.
        assertTrue(legacy.hasChatTrust(single))
        assertFalse(legacy.hasUserChatTrust(single))
        assertFalse(legacy.hasProgrammingTrust(single))
        val credentialId = single.resolvedCredentials().single().credentialId
        assertFalse(legacy.isChatTrustSufficientForModel(single, credentialId, model))
        val future = Model(modelId = "future-model", chatSupported = true)
        assertFalse(legacy.isChatTrustSufficientForModel(single, credentialId, future))
    }

    @Test
    fun legacyConsentNeedsFingerprintProofAndSingleCredential() {
        // Multi-key field: the legacy grant cannot prove which key it
        // covered, so it must not spread to every credential.
        val multiKey = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(
                providerAuthorizations = listOf(
                    ProviderRoutingAuthorization(provider.id, legacyProviderConnectionFingerprint(provider)),
                ),
            ),
        ).normalized()
        assertTrue(multiKey.freeRouter.routeConsents.isEmpty())
        assertFalse(multiKey.hasChatTrust(provider))

        // Fingerprint mismatch: key/endpoint changed since authorization.
        val single = provider.copy(apiKey = "fake-key-one")
        val changed = Settings(
            providers = listOf(single),
            freeRouter = FreeRouterSettings(
                providerAuthorizations = listOf(
                    ProviderRoutingAuthorization(single.id, "0".repeat(64)),
                ),
                costAcknowledgements = listOf(
                    ModelCostAcknowledgement(single.id, model.id, "0".repeat(64)),
                ),
            ),
        ).normalized()
        assertTrue(changed.freeRouter.routeConsents.isEmpty())
        assertFalse(changed.hasChatTrust(single))

        // A proven per-model acknowledgement never scales into user trust
        // for the whole provider: migration-source chat trust at most, so
        // this unknown-price model still cannot enter Automatic.
        val acked = Settings(
            providers = listOf(single),
            freeRouter = FreeRouterSettings(
                costAcknowledgements = listOf(
                    ModelCostAcknowledgement(single.id, model.id, legacyModelCheckFingerprint(single, model)),
                ),
            ),
        ).normalized()
        assertTrue(acked.hasChatTrust(single))
        assertFalse(acked.hasUserChatTrust(single))
        assertFalse(
            acked.isChatTrustSufficientForModel(
                single, single.resolvedCredentials().single().credentialId, model,
            ),
        )
        assertFalse(acked.hasProgrammingTrust(single))
    }

    @Test
    fun providerLevelConsentSeesAnyCredentialNotJustFirst() {
        val second = provider.resolvedCredentials()[1]
        val settings = Settings(providers = listOf(provider))
            .withProviderTrustForCredentials(provider, setOf(second.credentialId), chat = true)
        assertTrue(settings.hasChatTrust(provider))
        assertFalse(settings.hasChatTrust(provider.resolvedCredentials()[0].provider))
        assertTrue(settings.hasChatTrust(second.provider))
    }

    @Test
    fun chatTrustIncludesBackgroundProbesAndUncheckRevokes() {
        // Modelos v2: one chat trust per provider covers automatic chat
        // and background health probes; there is no probe-only grant.
        val single = provider.copy(apiKey = "fake-key-one")
        val trusted = Settings(providers = listOf(single)).withProviderTrust(single, chat = true)
        assertTrue(trusted.hasChatTrust(single))
        assertFalse(trusted.hasProgrammingTrust(single))

        val routed = trusted.withProviderTrust(single, programming = true)
        val unchecked = routed.revokeProviderTrust(single, chat = true)
        assertFalse(unchecked.hasChatTrust(single))
        // Programming trust is separate and survives chat revocation.
        assertTrue(unchecked.hasProgrammingTrust(single))
    }

    @Test
    fun unknownPricingComponentBlocksZeroPrice() {
        val openRouter = ProviderSetting.OpenAI(
            baseUrl = "https://openrouter.ai/api/v1",
            apiKey = "fake-key-one",
            models = listOf(model),
        )
        val settings = Settings(providers = listOf(openRouter))
        val unknownPositive = model.copy(
            pricing = ModelPricing(prompt = "0", completion = "0", other = mapOf("web_search" to "0.01")),
        )
        assertEquals(CostState.PAID_OR_UNKNOWN_BLOCKED, settings.costState(openRouter, unknownPositive))
        assertFalse(isAutomaticRouteCandidate(openRouter, unknownPositive))
        val unreadable = model.copy(
            pricing = ModelPricing(prompt = "0", completion = "0", other = mapOf("surcharge" to "per-request")),
        )
        assertEquals(CostState.PAID_OR_UNKNOWN_BLOCKED, settings.costState(openRouter, unreadable))
        assertFalse(isAutomaticRouteCandidate(openRouter, unreadable))
        val allZero = model.copy(
            pricing = ModelPricing(prompt = "0", completion = "0", other = mapOf("web_search" to "0")),
        )
        assertEquals(CostState.ZERO_PRICE_CONFIRMED, settings.costState(openRouter, allZero))
    }

    @Test
    fun catalogMergeDropsUnconfirmedContext() {
        val single = provider.copy(apiKey = "fake-key-one")
        val settings = Settings(providers = listOf(single))
        val merged = settings.mergeProviderCatalog(single, listOf(model.copy(contextLength = null, maxOutputTokens = null)), now = 10)
        assertEquals(null, merged.providers.single().models.single().contextLength)
        assertEquals(null, merged.providers.single().models.single().maxOutputTokens)
    }

    @Test
    fun accountIdentitySurvivesAccessTokenRefresh() {
        val account = ProviderSetting.ChatGPT(
            models = listOf(model),
            credential = OAuthCredential(
                accessToken = "fake-access-one",
                refreshToken = "fake-refresh",
                accountId = "fake-account",
            ),
        )
        val refreshed = account.copy(
            credential = account.credential!!.copy(accessToken = "fake-access-two", refreshToken = "fake-refresh-two"),
        )
        assertEquals(
            account.resolvedCredentials().single().credentialId,
            refreshed.resolvedCredentials().single().credentialId,
        )
        assertEquals(modelCheckFingerprint(account, model), modelCheckFingerprint(refreshed, model))
        val otherAccount = account.copy(credential = account.credential!!.copy(accountId = "fake-other"))
        assertNotEquals(
            account.resolvedCredentials().single().credentialId,
            otherAccount.resolvedCredentials().single().credentialId,
        )
    }

    @Test
    fun priceChangeToPositiveBlocksAndCatalogMergeUpdatesLimits() {
        val openRouter = ProviderSetting.OpenAI(
            baseUrl = "https://openrouter.ai/api/v1",
            apiKey = "fake",
            models = listOf(model.copy(pricing = ModelPricing(prompt = "0", completion = "0"))),
        )
        val settings = Settings(providers = listOf(openRouter))
        assertEquals(CostState.ZERO_PRICE_CONFIRMED, settings.costState(openRouter, openRouter.models.single()))
        val fresh = model.copy(
            contextLength = 32_768,
            maxOutputTokens = 4096,
            pricing = ModelPricing(prompt = "0.000001", completion = "0"),
        )
        val merged = settings.mergeProviderCatalog(openRouter, listOf(fresh), now = 10)
        val mergedModel = merged.providers.single().models.single()
        assertEquals(32_768, mergedModel.contextLength)
        assertEquals(4096, mergedModel.maxOutputTokens)
        assertEquals(CostState.PAID_OR_UNKNOWN_BLOCKED, merged.costState(merged.providers.single(), mergedModel))
        assertFalse(isAutomaticRouteCandidate(merged.providers.single(), mergedModel))
    }

    @Test
    fun legacyInventedContextBecomesUnknown() {
        val legacy = Settings(
            providers = listOf(provider.copy(models = listOf(model.copy(contextLength = 1_000_000)))),
        ).normalized()
        assertEquals(null, legacy.providers.single { it.id == provider.id }.models.single().contextLength)
        // One-time only: a genuine 1M window confirmed later survives.
        val confirmed = legacy.copy(
            providers = legacy.providers.map { p ->
                p.copyProvider(models = p.models.map { it.copy(contextLength = 1_000_000) })
            },
        ).normalized()
        assertEquals(1_000_000, confirmed.providers.single { it.id == provider.id }.models.single().contextLength)
    }

    @Test
    fun catalogIdentityIsStableNonSecretAndSeparateFromConsentIdentity() {
        val rotated = provider.copy(apiKey = "fake-key-three, fake-key-four")
        // Key rotation keeps catalog identity (state survives restarts even
        // with ephemeral consent identities) but not credential identity.
        assertEquals(providerCatalogFingerprint(provider), providerCatalogFingerprint(rotated))
        assertEquals(providerCatalogFingerprint(provider), providerCatalogFingerprint(provider.copy(name = "Renamed")))
        assertNotEquals(
            provider.resolvedCredentials()[0].credentialId,
            rotated.resolvedCredentials()[0].credentialId,
        )
        assertFalse(providerCatalogFingerprint(provider).contains("fake-key"))
        // Endpoint change is a different catalog.
        assertNotEquals(
            providerCatalogFingerprint(provider),
            providerCatalogFingerprint(provider.copy(baseUrl = "https://other.test/v1")),
        )
        // Stored catalog state is still found after key rotation.
        val merged = Settings(providers = listOf(provider))
            .mergeProviderCatalog(provider, listOf(model), now = 10)
        val afterRotation = merged.copy(providers = listOf(rotated))
        assertEquals(10L, afterRotation.catalogState(rotated)?.attemptedAt)
        assertEquals(providerCatalogFingerprint(provider), merged.freeRouter.catalogs.single().fingerprint)
    }

    @Test
    fun selectionModeDefaultsToAutoAndPinIsExplicit() {
        // Fatia 1: Automatic is the factory default on a clean install.
        assertEquals(ModelSelectionMode.AUTO, FreeRouterSettings().selectionMode)
        val pinned = Settings(freeRouter = FreeRouterSettings(selectionMode = ModelSelectionMode.PINNED))
        assertEquals(ModelSelectionMode.PINNED, pinned.freeRouter.selectionMode)
    }
}
