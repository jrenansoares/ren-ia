package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.withoutInvalidReferences
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Fatia C (disponibilidade/performance): achados 7, 9, 6, 10 do Antigravity.
 * Normalização e lookups de quota/telemetria lineares em upgrade grande
 * (20 provedores × 300 modelos), caches com teto LRU sem clear() total,
 * fallback ephemeral fora do cache, memo sem fingerprint obsoleto, manual
 * explícito drenando com probes pausados e watchdog com polling pós-commit
 * espaçado. Orçamentos generosos: só pegam o quadrático de volta.
 */
class FatiaCPerformanceTest {

    private fun bigProviders() = (1..20).map { p ->
        ProviderSetting.OpenAI(
            name = "Provider$p",
            baseUrl = "https://api$p.example.com/v1",
            apiKey = "sk-test-$p",
            models = (1..300).map { m ->
                Model(modelId = "model-$m", displayName = "model-$m", chatSupported = true, contextLength = 128_000)
            },
        )
    }

    private fun bigSettings(): Settings {
        val providers = bigProviders()
        val quota = providers.flatMap { p ->
            val cred = p.resolvedCredentials().single().credentialId
            p.models.map { m -> RouteQuotaState(p.id, cred, m.id, cooldownUntil = 42L) } +
                RouteQuotaState(p.id, cred, null, cooldownUntil = 7L)
        }
        val telemetry = providers.flatMap { p ->
            val credential = p.resolvedCredentials().single()
            p.models.flatMap { m ->
                TelemetryMode.entries.flatMap { mode ->
                    InputSizeBucket.entries.map { bucket ->
                        RouteTelemetryStats(
                            providerId = p.id,
                            credentialId = credential.credentialId,
                            modelId = m.id,
                            fingerprint = modelCheckFingerprint(credential.provider, m),
                            mode = mode,
                            inputBucket = bucket,
                            sampleCount = 3L,
                        )
                    }
                }
            }
        }
        val checks = providers.flatMap { p -> p.models.map { m ->
            ModelCheck(p.id, m.id, "fp", 1L, 1L, ModelCheckStatus.OK)
        } }
        val health = providers.flatMap { p -> p.models.map { m -> ModelRouteHealth(p.id, m.id, "fp") } }
        return Settings(
            providers = providers,
            freeRouter = FreeRouterSettings(
                modelChecks = checks,
                routeHealth = health,
                quotaStates = quota,
                routeTelemetry = telemetry,
                routeConsents = providers.flatMap { p ->
                    val cred = p.resolvedCredentials().single().credentialId
                    p.models.map { m -> RouteConsent(p.id, cred, m.id, m.modelId, setOf(ConsentScope.CHAT)) }
                },
                costAcknowledgements = providers.flatMap { p ->
                    p.models.map { m -> ModelCostAcknowledgement(p.id, m.id, "fp") }
                },
            ),
        )
    }

    @Test
    fun bigUpgradeNormalizationAndLookupsStayFastOnRepeat() {
        val settings = bigSettings()
        // Warm up JIT + caches once, then measure the repeat pass like a
        // recomposition / settings reload on main after a real upgrade.
        settings.withoutInvalidReferences()
        val t0 = System.nanoTime()
        val normalized = settings.withoutInvalidReferences()
        val normalizeMs = (System.nanoTime() - t0) / 1_000_000
        println("BENCH fatiaC normalize20x300 ${normalizeMs}ms")
        assertEquals(20 * 300, normalized.freeRouter.modelChecks.size)
        assertEquals(20 * 301, normalized.freeRouter.quotaStates.size)
        assertEquals(20 * 300 * 6, normalized.freeRouter.routeTelemetry.size)
        assertTrue("normalize took ${normalizeMs}ms", normalizeMs < 750)

        fun lookupPass(): Int {
            var found = 0
            for (p in settings.providers) {
                if (settings.credentialQuotaState(p)?.cooldownUntil == 7L) found++
                for (m in p.models) {
                    if (settings.routeQuotaState(p, m)?.cooldownUntil == 42L) found++
                    if (settings.routeTelemetry(p, m, TelemetryMode.CHAT, InputSizeBucket.SHORT)?.sampleCount == 3L) found++
                    found += settings.routeTelemetryForMode(p, m, TelemetryMode.CHAT).size
                }
            }
            return found
        }
        assertEquals(20 + 20 * 300 * 5, lookupPass())
        val t1 = System.nanoTime()
        assertEquals(20 + 20 * 300 * 5, lookupPass())
        val lookupMs = (System.nanoTime() - t1) / 1_000_000
        println("BENCH fatiaC quotaTelemetryLookups20x300 ${lookupMs}ms")
        assertTrue("quota/telemetry lookups took ${lookupMs}ms", lookupMs < 750)
    }

    @Test
    fun withoutInvalidReferencesDropsOrphansAndKeepsValid() {
        val model = Model(modelId = "m1", chatSupported = true)
        val provider = ProviderSetting.OpenAI(
            name = "P", baseUrl = "https://p.example.com/v1", apiKey = "sk-1", models = listOf(model),
        )
        val cred = provider.resolvedCredentials().single().credentialId
        val ghostProvider = Uuid.random()
        val ghostModel = Uuid.random()
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(
                quotaStates = listOf(
                    RouteQuotaState(provider.id, cred, model.id),
                    RouteQuotaState(provider.id, cred, null),
                    RouteQuotaState(provider.id, cred, ghostModel),
                    RouteQuotaState(ghostProvider, cred, model.id),
                ),
                routeTelemetry = listOf(
                    RouteTelemetryStats(provider.id, cred, model.id, "fp", TelemetryMode.CHAT, InputSizeBucket.SHORT),
                    RouteTelemetryStats(provider.id, cred, ghostModel, "fp", TelemetryMode.CHAT, InputSizeBucket.SHORT),
                ),
                routeConsents = listOf(
                    RouteConsent(provider.id, cred, null, scopes = setOf(ConsentScope.CHAT), includeFutureModels = true),
                    RouteConsent(provider.id, cred, ghostModel, scopes = setOf(ConsentScope.CHAT)),
                ),
                providerTrusts = listOf(
                    ProviderTrust(provider.id, cred, chat = true, grantedAt = 1L),
                    ProviderTrust(provider.id, "rotated-away", chat = true, grantedAt = 1L),
                ),
            ),
        )
        val normalized = settings.withoutInvalidReferences()
        assertEquals(2, normalized.freeRouter.quotaStates.size)
        assertEquals(1, normalized.freeRouter.routeTelemetry.size)
        assertEquals(1, normalized.freeRouter.routeConsents.size)
        assertEquals(1, normalized.freeRouter.providerTrusts.size)
        assertEquals(cred, normalized.freeRouter.providerTrusts.single().credentialId)
    }

    @Test
    fun quotaAndTelemetryIndexPreservesLastWins() {
        val model = Model(modelId = "m1", chatSupported = true)
        val provider = ProviderSetting.OpenAI(
            name = "P", baseUrl = "https://p.example.com/v1", apiKey = "sk-1", models = listOf(model),
        )
        val credential = provider.resolvedCredentials().single()
        val fp = modelCheckFingerprint(credential.provider, model)
        val settings = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(
                quotaStates = listOf(
                    RouteQuotaState(provider.id, credential.credentialId, model.id, cooldownUntil = 1L),
                    RouteQuotaState(provider.id, credential.credentialId, model.id, cooldownUntil = 2L),
                    RouteQuotaState(provider.id, credential.credentialId, null, cooldownUntil = 3L),
                    RouteQuotaState(provider.id, credential.credentialId, null, cooldownUntil = 4L),
                ),
                routeTelemetry = listOf(
                    RouteTelemetryStats(provider.id, credential.credentialId, model.id, fp, TelemetryMode.CHAT, InputSizeBucket.SHORT, sampleCount = 1L),
                    RouteTelemetryStats(provider.id, credential.credentialId, model.id, fp, TelemetryMode.CHAT, InputSizeBucket.SHORT, sampleCount = 2L),
                    RouteTelemetryStats(provider.id, credential.credentialId, model.id, fp, TelemetryMode.CHAT, InputSizeBucket.LONG, sampleCount = 3L),
                ),
            ),
        )
        assertEquals(2L, settings.routeQuotaState(provider, model)?.cooldownUntil)
        assertEquals(4L, settings.credentialQuotaState(provider)?.cooldownUntil)
        assertEquals(
            2L,
            settings.routeTelemetry(provider, model, TelemetryMode.CHAT, InputSizeBucket.SHORT)?.sampleCount,
        )
        assertEquals(3, settings.routeTelemetryForMode(provider, model, TelemetryMode.CHAT).size)
    }

    @Test
    fun identityMemoEvictsLeastRecentlyUsedInsteadOfClearingAll() {
        val owners = (1..140).map { Any() }
        var computes = 0
        owners.forEachIndexed { i, owner ->
            identityMemo(owner, "k") { computes++; "v$i" }
        }
        // Cap is 128 owners: the oldest few are evicted, the recent ones
        // survive — a clear() would have wiped every entry at 129.
        val before = computes
        assertEquals("v139", identityMemo(owners[139], "k") { computes++; "new" })
        assertEquals("v100", identityMemo(owners[100], "k") { computes++; "new" })
        assertEquals("recent entries must survive eviction", before, computes)
        identityMemo(owners[0], "k") { computes++; "recomputed" }
        assertEquals("oldest entry must be evicted", before + 1, computes)
    }

    
    
    @Test
    fun memoDoesNotServeStaleFingerprintWhenModelFieldsChangeUnderSameId() {
        val model = Model(modelId = "m1", chatSupported = true)
        val provider = ProviderSetting.OpenAI(
            name = "P", baseUrl = "https://p.example.com/v1", apiKey = "sk-1", models = listOf(model),
        )
        val original = modelCheckFingerprint(provider, model)
        val renamedText = model.copy(modelId = "m2")
        assertNotEquals(original, modelCheckFingerprint(provider, renamedText))
        val withHeader = model.copy(customHeaders = listOf(CustomHeader("X-Test", "1")))
        assertNotEquals(original, modelCheckFingerprint(provider, withHeader))
        // Same fields again: memo still serves the same fingerprint.
        assertEquals(original, modelCheckFingerprint(provider, model.copy()))
        assertNotEquals(
            legacyModelCheckFingerprint(provider, model),
            legacyModelCheckFingerprint(provider, renamedText),
        )
    }

    
    

    @Test
    fun boundedLruCacheEvictsEldestAndKeepsTouched() {
        val cache = BoundedLruCache<String, Int>(maxEntries = 4)
        cache.put("a", 1); cache.put("b", 2); cache.put("c", 3); cache.put("d", 4)
        assertEquals(1, cache.get("a"))
        cache.put("e", 5)
        assertEquals(4, cache.size())
        assertEquals(1, cache.get("a"))
        assertEquals(null, cache.get("b"))
        assertEquals(5, cache.get("e"))
    }

    @Test
    fun ephemeralIdentityIsNotCached() {
        val before = routeIdentityCacheSizeForTest()
        val identity = routeIdentityHex("fatia-c-ephemeral-probe-${System.nanoTime()}")
        if (identity.startsWith("ephemeral:")) {
            assertEquals(
                "ephemeral fallback must not enter the identity cache",
                before,
                routeIdentityCacheSizeForTest(),
            )
        }
    }

    @Test
    fun manualExplicitCheckDrainsEvenWhenProbesPaused() {
        assertTrue(shouldScheduleModelCheckDrain(isSingleManual = true, schedulerPaused = true, probesPaused = true))
        assertTrue(shouldScheduleModelCheckDrain(isSingleManual = true, schedulerPaused = false, probesPaused = true))
        assertFalse(shouldScheduleModelCheckDrain(isSingleManual = false, schedulerPaused = false, probesPaused = true))
        assertFalse(shouldScheduleModelCheckDrain(isSingleManual = false, schedulerPaused = true, probesPaused = false))
        assertTrue(shouldScheduleModelCheckDrain(isSingleManual = false, schedulerPaused = false, probesPaused = false))
    }

    @Test
    fun watchdogPollsSlowlyAfterCommitAndFastBefore() {
        assertEquals(50L, watchdogPollMs(committed = false, silenceLimitMs = 30_000L))
        assertEquals(10L, watchdogPollMs(committed = false, silenceLimitMs = 50L))
        assertEquals(1_000L, watchdogPollMs(committed = true, silenceLimitMs = 120_000L))
        assertTrue(watchdogPollMs(committed = true, silenceLimitMs = 300L) <= 300L)
    }

    @Test
    fun emptyRecordListsDoNotShareAnIndex() {
        // emptyList() is a singleton: checks/health/quota/telemetry owners
        // collide unless the record kind is part of the index cache key.
        val model = Model(modelId = "m1", chatSupported = true)
        val provider = ProviderSetting.OpenAI(
            name = "P", baseUrl = "https://p.example.com/v1", apiKey = "sk-1", models = listOf(model),
        )
        val credential = provider.resolvedCredentials().single()
        val empty = Settings(providers = listOf(provider), freeRouter = FreeRouterSettings())
        assertEquals(null, empty.routeQuotaState(provider, model))
        assertEquals(null, empty.modelCheck(provider, model))
        assertEquals(null, empty.routeHealth(provider, model))
        assertEquals(
            null,
            empty.routeTelemetry(provider, model, TelemetryMode.CHAT, InputSizeBucket.SHORT),
        )
        val withQuota = Settings(
            providers = listOf(provider),
            freeRouter = FreeRouterSettings(
                quotaStates = listOf(
                    RouteQuotaState(provider.id, credential.credentialId, model.id, cooldownUntil = 9L),
                ),
            ),
        )
        assertEquals(9L, withQuota.routeQuotaState(provider, model)?.cooldownUntil)
        assertEquals(
            null,
            withQuota.routeTelemetry(provider, model, TelemetryMode.CHAT, InputSizeBucket.SHORT),
        )
        assertEquals(null, withQuota.modelCheck(provider, model))
    }
}
