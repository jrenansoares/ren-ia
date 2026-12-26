package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.normalized
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelPricing
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.RateLimitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class Phase2Slice1FiltersAndPriorsTest {
    private fun baseModel(
        id: String = "meta-llama/llama-3.3-70b-instruct",
        contextLength: Int? = 65_536,
        pricing: ModelPricing? = null,
        modalities: List<Modality> = listOf(Modality.TEXT),
        abilities: List<ModelAbility> = emptyList(),
    ) = Model(
        modelId = id,
        displayName = id,
        chatSupported = true,
        contextLength = contextLength,
        pricing = pricing,
        inputModalities = modalities,
        abilities = abilities,
    )

    private fun provider(
        name: String = "TestAPI",
        baseUrl: String = "https://example.test/v1",
        apiKey: String = "fake-key-alpha",
        enabled: Boolean = true,
        models: List<Model>,
    ) = ProviderSetting.OpenAI(
        name = name,
        baseUrl = baseUrl,
        apiKey = apiKey,
        enabled = enabled,
        models = models,
    )

    private fun readySettings(
        prov: ProviderSetting,
        model: Model,
        now: Long = 10_000L,
        toolsVerified: Boolean = false,
    ): Settings {
        val creds = prov.resolvedCredentials()
        var s = Settings(
            providers = listOf(prov),
            freeRouter = FreeRouterSettings(
                enabled = true,
                approvedModelIds = listOf(model.id),
            ),
        ).grantConsent(prov, listOf(model), setOf(ConsentScope.PROBE, ConsentScope.CHAT))
        creds.forEach { cred ->
            s = s.recordModelCheck(
                ModelCheck(
                    providerId = prov.id,
                    modelId = model.id,
                    fingerprint = modelCheckFingerprint(cred.provider, model),
                    checkedAt = now,
                    durationMs = 120L,
                    status = ModelCheckStatus.OK,
                    toolsVerified = toolsVerified,
                    credentialId = cred.credentialId,
                ),
            )
        }
        return s
    }

    @Test
    fun hardFiltersReportExactReadableBlockReasons() {
        val now = 1_000_000L
        val mDisabled = baseModel("m-disabled")
        val pDisabled = provider(enabled = false, models = listOf(mDisabled))

        val mNoKey = baseModel("m-nokey")
        val pNoKey = provider(apiKey = "", models = listOf(mNoKey))

        val mPaid = baseModel("m-paid", pricing = ModelPricing(prompt = "0.001", completion = "0.002"))
        val mUnreadable = baseModel("m-unreadable", pricing = ModelPricing(prompt = "0", completion = "variable"))
        val mExcluded = baseModel("m-excluded")
        val mUnapproved = baseModel("m-unapproved")
        val mNoConsent = baseModel("m-noconsent")
        val mUnchecked = baseModel("m-unchecked")
        val mGood = baseModel("m-good", contextLength = 16_384, modalities = listOf(Modality.TEXT))
        val mUnknownCtx = baseModel("m-unknown-ctx", contextLength = null)
        val pMain = provider(
            models = listOf(mPaid, mUnreadable, mExcluded, mUnapproved, mNoConsent, mUnchecked, mGood, mUnknownCtx),
        )
        val mainCred = pMain.resolvedCredentials().single()

        var settings = Settings(
            providers = listOf(pDisabled, pNoKey, pMain),
            freeRouter = FreeRouterSettings(
                enabled = true,
                approvedModelIds = listOf(
                    mDisabled.id, mNoKey.id, mPaid.id, mUnreadable.id,
                    mExcluded.id, mNoConsent.id, mUnchecked.id, mGood.id, mUnknownCtx.id,
                ),
                excludedModelIds = listOf(mExcluded.id),
            ),
        ).grantConsent(pMain, listOf(mPaid, mUnreadable, mExcluded, mUnapproved, mUnchecked, mGood, mUnknownCtx), setOf(ConsentScope.CHAT))

        listOf(mGood, mUnknownCtx, mNoConsent).forEach { m ->
            settings = settings.recordModelCheck(
                ModelCheck(pMain.id, m.id, modelCheckFingerprint(mainCred.provider, m), now, 100L, ModelCheckStatus.OK, credentialId = mainCred.credentialId),
            )
        }

        val baseReport = settings.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now))
        assertEquals(setOf(mGood.id, mUnknownCtx.id), baseReport.eligible.map { it.model.id }.toSet())

        val reasonByModel = baseReport.blocked.associate { it.model.id to it.reason }
        assertEquals(RouteBlockReason.PROVIDER_DISABLED, reasonByModel[mDisabled.id])
        assertEquals(RouteBlockReason.MISSING_CREDENTIAL, reasonByModel[mNoKey.id])
        assertEquals(RouteBlockReason.PAID_OR_UNREADABLE_PRICE, reasonByModel[mPaid.id])
        assertEquals(RouteBlockReason.PAID_OR_UNREADABLE_PRICE, reasonByModel[mUnreadable.id])
        assertEquals(RouteBlockReason.EXCLUDED_BY_USER, reasonByModel[mExcluded.id])
        assertEquals(RouteBlockReason.NOT_APPROVED, reasonByModel[mUnapproved.id])
        assertEquals(RouteBlockReason.MISSING_CONSENT, reasonByModel[mNoConsent.id])
        assertEquals(RouteBlockReason.NOT_VERIFIED_CHECK, reasonByModel[mUnchecked.id])
        assertTrue(baseReport.blocked.all { it.readableReason.isNotBlank() })

        // Vision, tools, and known context requirements produce dedicated block reasons; unknown context never passes.
        val visionReport = settings.evaluateAutomaticRoutes(
            RouteHardFilterSpec(requireVision = true, now = now),
        )
        assertEquals(RouteBlockReason.MISSING_VISION_CAPABILITY, visionReport.blocked.first { it.model.id == mGood.id }.reason)

        val toolsReport = settings.evaluateAutomaticRoutes(
            RouteHardFilterSpec(requireTools = true, now = now),
        )
        assertEquals(RouteBlockReason.MISSING_TOOLS_CAPABILITY, toolsReport.blocked.first { it.model.id == mGood.id }.reason)

        val ctxReport = settings.evaluateAutomaticRoutes(
            RouteHardFilterSpec(minContextTokens = 32_768, now = now),
        )
        assertEquals(RouteBlockReason.INSUFFICIENT_CONTEXT, ctxReport.blocked.first { it.model.id == mGood.id }.reason)
        assertEquals(RouteBlockReason.UNKNOWN_CONTEXT_FOR_REQUIREMENT, ctxReport.blocked.first { it.model.id == mUnknownCtx.id }.reason)

        // Pin filter blocks non-pinned routes explicitly.
        val pinReport = settings.evaluateAutomaticRoutes(
            RouteHardFilterSpec(pinnedModelId = mGood.id, now = now),
        )
        assertEquals(listOf(mGood.id), pinReport.eligible.map { it.model.id })
        assertEquals(RouteBlockReason.NOT_PINNED_MODEL, pinReport.blocked.first { it.model.id == mUnknownCtx.id }.reason)
    }

    @Test
    fun hardFiltersRespectCooldownQuotaExhaustionAndMultiKeyIsolation() {
        val now = 2_000_000L
        val m = baseModel("meta-llama/llama-3.3-70b-instruct")
        val p = provider(apiKey = "fake-key-one, fake-key-two", models = listOf(m))
        val creds = p.resolvedCredentials()
        val settings = readySettings(p, m, now = now)

        // Put credential 1 into 401 credential cooldown; credential 2 stays eligible.
        val afterAuthFail = settings.recordRouteObservation(
            FreeRoute(creds[0].provider, m, credentialId = creds[0].credentialId),
            RouteObservation(succeeded = false, durationMs = 50L, httpStatus = 401),
            now = now,
        )
        val reportAfterAuth = afterAuthFail.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now + 1_000L))
        assertEquals(1, reportAfterAuth.eligible.size)
        assertEquals(creds[1].credentialId, reportAfterAuth.eligible.single().credentialId)
        assertEquals(RouteBlockReason.CREDENTIAL_IN_COOLDOWN, reportAfterAuth.blocked.single().reason)

        // Put credential 2 into exhausted known quota (remainingRequests = 0 until reset).
        val afterQuotaExhausted = afterAuthFail.recordRouteObservation(
            FreeRoute(creds[1].provider, m, credentialId = creds[1].credentialId),
            RouteObservation(
                succeeded = true,
                durationMs = 100L,
                responseMetadata = me.rerere.ai.provider.ProviderResponseMetadata(
                    httpStatus = 200,
                    rateLimit = RateLimitInfo(remainingRequests = 0L, limitRequests = 30L, resetRequestsMs = 30_000L),
                ),
            ),
            now = now + 1_000L,
        )
        val exhaustedReport = afterQuotaExhausted.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now + 5_000L))
        assertTrue(exhaustedReport.eligible.isEmpty())
        assertEquals(
            RouteBlockReason.QUOTA_EXHAUSTED,
            exhaustedReport.blocked.first { it.credentialId == creds[1].credentialId }.reason,
        )

        // After reset time passes, credential 2 becomes eligible again.
        val recoveredReport = afterQuotaExhausted.evaluateAutomaticRoutes(RouteHardFilterSpec(now = now + 35_000L))
        assertEquals(1, recoveredReport.eligible.size)
        assertEquals(creds[1].credentialId, recoveredReport.eligible.single().credentialId)
    }

    @Test
    fun qualityPriorIsVersionedWithDateSourceAndOrdersModelFamiliesSensibly() {
        val prov = provider(models = emptyList())
        val flagship = baseQualityPrior(prov, baseModel("deepseek/deepseek-r1"))
        val mid = baseQualityPrior(prov, baseModel("meta-llama/llama-3.3-70b-instruct"))
        val compact = baseQualityPrior(prov, baseModel("meta-llama/llama-3.1-8b-instant"))
        val distilledSmall = baseQualityPrior(prov, baseModel("deepseek/deepseek-r1-distill-qwen-1.5b"))
        val unknown = baseQualityPrior(prov, baseModel("vendor/mystery-model-x"))
        val starterProvider = ProviderSetting.OpenAI(
            name = "Ren Starter",
            baseUrl = "https://text.pollinations.ai/openai",
            apiKey = "",
        )
        val starter = baseQualityPrior(starterProvider, baseModel("openai-fast"))

        assertTrue(flagship.catalogVersion.isNotBlank())
        assertTrue(Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(flagship.updatedDate))
        assertTrue(flagship.source.isNotBlank())
        assertFalse(flagship.isUserOverride)

        assertTrue("Flagship (${flagship.chatScore}) should outrank mid (${mid.chatScore})", flagship.chatScore > mid.chatScore)
        assertTrue("Mid (${mid.chatScore}) should outrank compact (${compact.chatScore})", mid.chatScore > compact.chatScore)
        assertTrue("Compact (${compact.chatScore}) should outrank tiny distilled (${distilledSmall.chatScore})", compact.chatScore > distilledSmall.chatScore)
        assertTrue("Distilled 1.5b must not inherit flagship prior", distilledSmall.chatScore < 50)
        assertTrue("Unknown model must stay conservative below complex/coding floors", unknown.chatScore < 70 && unknown.codingScore < 60)
        assertTrue("Keyless starter must stay below coding floor", starter.codingScore < 60)
    }

    @Test
    fun userQualityOverrideAppliesClampsPersistsAndClearsWithoutLeakingSecrets() {
        val model = baseModel("meta-llama/llama-3.1-8b-instant")
        val prov = provider(apiKey = "super-secret-do-not-leak", models = listOf(model))
        val base = Settings(providers = listOf(prov))
        val defaultPrior = base.effectiveQualityPrior(prov, model)
        assertFalse(defaultPrior.isUserOverride)

        val overridden = base.withModelQualityOverride(
            modelId = model.id,
            chatQuality = 140, // clamps to 100
            codingQuality = 77,
            now = 5_000L,
        )
        val json = Json.encodeToString(overridden.freeRouter)
        assertFalse(json.contains("super-secret-do-not-leak"))
        val decoded = overridden.copy(
            freeRouter = Json.decodeFromString<FreeRouterSettings>(json),
        ).normalized()

        val effective = decoded.effectiveQualityPrior(prov, model)
        assertTrue(effective.isUserOverride)
        assertEquals(100, effective.chatScore)
        assertEquals(77, effective.codingScore)
        assertEquals(defaultPrior.catalogVersion, effective.catalogVersion)
        assertNotNull(effective.source)

        // Removing the model prunes the orphaned override during normalization.
        val pruned = decoded.copy(providers = listOf(prov.copy(models = emptyList()))).normalized()
        assertTrue(pruned.freeRouter.modelQualityOverrides.isEmpty())

        // Explicit clear restores base prior.
        val cleared = decoded.clearModelQualityOverride(model.id)
        val restored = cleared.effectiveQualityPrior(prov, model)
        assertFalse(restored.isUserOverride)
        assertEquals(defaultPrior.chatScore, restored.chatScore)
        assertEquals(defaultPrior.codingScore, restored.codingScore)

        // Orphan override UUID never causes crashes.
        val orphanOnly = base.withModelQualityOverride(Uuid.random(), chatQuality = 88).normalized()
        assertTrue(orphanOnly.freeRouter.modelQualityOverrides.isEmpty())
    }
}
