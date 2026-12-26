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
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(enabled = true, approvedModelIds = listOf(model.id)),
        ).grantConsent(provider, listOf(model), setOf(ConsentScope.PROBE, ConsentScope.CHAT))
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
    fun legacyConsentMigratesToExistingModelsProbeAndChatOnly() {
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
        assertTrue(legacy.hasProbeConsent(single, model))
        assertTrue(legacy.hasChatConsent(single, model))
        assertFalse(legacy.hasProgrammingConsent(single, model))
        // A model that appears later is not covered by the legacy grant.
        val future = Model(modelId = "future-model", chatSupported = true)
        assertFalse(legacy.hasChatConsent(single, future))
        assertFalse(legacy.hasProbeConsent(single, future))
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
        assertFalse(multiKey.hasProbeConsent(provider, model))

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
        assertFalse(changed.hasChatConsent(single, model))

        // Proven per-model acknowledgement migrates for that model only.
        val acked = Settings(
            providers = listOf(single),
            freeRouter = FreeRouterSettings(
                costAcknowledgements = listOf(
                    ModelCostAcknowledgement(single.id, model.id, legacyModelCheckFingerprint(single, model)),
                ),
            ),
        ).normalized()
        assertTrue(acked.hasProbeConsent(single, model))
        assertTrue(acked.hasChatConsent(single, model))
        assertFalse(acked.hasProgrammingConsent(single, model))
    }

    @Test
    fun providerLevelConsentSeesAnyCredentialNotJustFirst() {
        val second = provider.resolvedCredentials()[1]
        val settings = Settings(providers = listOf(provider))
            .grantConsentToCredentials(provider, setOf(second.credentialId), listOf(model), setOf(ConsentScope.CHAT))
        assertTrue(settings.hasChatConsent(provider, model))
        assertFalse(settings.hasChatConsent(provider.resolvedCredentials()[0].provider, model))
        assertTrue(settings.hasChatConsent(second.provider, model))
    }

    @Test
    fun probeAuthorizationGrantsProbeOnlyAndUncheckRevokes() {
        val single = provider.copy(apiKey = "fake-key-one")
        val probed = Settings(providers = listOf(single)).authorizeProviderProbes(single)
        assertTrue(probed.hasProbeConsent(single, model))
        assertFalse(probed.hasChatConsent(single, model))

        val routed = probed.authorizeProviderRouting(single)
            .grantConsent(single, listOf(model), setOf(ConsentScope.PROGRAMMING))
        val unchecked = routed.revokeProviderConsent(single, setOf(ConsentScope.PROBE, ConsentScope.CHAT))
        assertFalse(unchecked.hasProbeConsent(single, model))
        assertFalse(unchecked.hasChatConsent(single, model))
        // Explicit PROGRAMMING consent is separate and survives.
        assertTrue(unchecked.hasProgrammingConsent(single, model))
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
    fun selectionModeDefaultsToPreferredAndPinIsExplicit() {
        assertEquals(ModelSelectionMode.PREFERRED, FreeRouterSettings().selectionMode)
        val pinned = Settings(freeRouter = FreeRouterSettings(selectionMode = ModelSelectionMode.PINNED))
        assertEquals(ModelSelectionMode.PINNED, pinned.freeRouter.selectionMode)
    }
}
