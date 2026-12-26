package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.ai.opencode.OpenCodeConfig
import br.com.projetoia.app.data.ai.opencode.OpenCodeModel
import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelPricing
import me.rerere.ai.provider.ProviderResponseMetadata
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.RateLimitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase3Slice2ProgrammingRankingTest {
    private fun configureAgentRoutes(
        providers: List<ProviderSetting>,
        now: Long = 100_000_000L,
        toolLevelByModel: Map<kotlin.uuid.Uuid, ToolCapabilityLevel> = emptyMap(),
        toolVerifiedAtByModel: Map<kotlin.uuid.Uuid, Long> = emptyMap(),
        grantProgramming: Set<kotlin.uuid.Uuid> = providers.flatMap { it.models }.map { it.id }.toSet(),
    ): Settings {
        val allIds = providers.flatMap { it.models }.map { it.id }
        var s = Settings(
            providers = providers,
            freeRouter = FreeRouterSettings(
                enabled = true,
                approvedModelIds = allIds,
                selectionMode = ModelSelectionMode.AUTO,
            ),
        )
        providers.forEach { provider ->
            val progModels = provider.models.filter { it.id in grantProgramming }
            if (progModels.isNotEmpty()) {
                s = s.grantConsent(provider, progModels, setOf(ConsentScope.PROBE, ConsentScope.CHAT, ConsentScope.PROGRAMMING))
            }
            provider.resolvedCredentials().forEach { cred ->
                provider.models.forEach { model ->
                    val level = toolLevelByModel[model.id] ?: ToolCapabilityLevel.AGENT
                    val verifiedAt = toolVerifiedAtByModel[model.id] ?: now
                    s = s.recordModelCheck(
                        ModelCheck(
                            providerId = provider.id,
                            modelId = model.id,
                            fingerprint = modelCheckFingerprint(cred.provider, model),
                            checkedAt = now,
                            durationMs = 120L,
                            status = ModelCheckStatus.OK,
                            toolsVerified = level != ToolCapabilityLevel.NONE,
                            credentialId = cred.credentialId,
                            toolLevel = level,
                            toolVerifiedAt = verifiedAt,
                            agentToolStatus = if (level == ToolCapabilityLevel.AGENT) ModelCheckStatus.OK else null,
                        ),
                    )
                }
            }
        }
        return s
    }

    @Test
    fun programmingHardFiltersEnforceConsentCostAgentContextOutputQuotaAndFloor60() {
        val now = 1_800_000_000_000L
        val mGood = Model(modelId = "qwen/qwen3-coder", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val mBasicOnly = Model(modelId = "deepseek/deepseek-v3", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val mExpired = Model(modelId = "deepseek/deepseek-r1", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val mBelowFloor = Model(modelId = "meta-llama/llama-3.1-8b-instant", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val mSmallOutput = Model(modelId = "qwen/qwen3-coder-small-out", chatSupported = true, contextLength = 131_072, maxOutputTokens = 1_024)
        val mUnknownCtx = Model(modelId = "qwen/qwen3-coder-noctx", chatSupported = true, contextLength = null, maxOutputTokens = 8_192)
        val mSmallCtx = Model(modelId = "qwen/qwen3-coder-16k", chatSupported = true, contextLength = 16_384, maxOutputTokens = 8_192)
        val mNoProgConsent = Model(modelId = "qwen/qwen3-coder-noconsent", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val mPaid = Model(
            modelId = "qwen/qwen3-coder-paid",
            chatSupported = true,
            contextLength = 131_072,
            maxOutputTokens = 8_192,
            pricing = ModelPricing(prompt = "0.001", completion = "0.002"),
        )
        val mOpaque = Model(
            modelId = "openrouter/free",
            chatSupported = true,
            contextLength = 131_072,
            maxOutputTokens = 8_192,
            pricing = ModelPricing(prompt = "0", completion = "0"),
        )

        val prov = ProviderSetting.OpenAI(
            name = "Prov",
            baseUrl = "https://example.test/v1",
            apiKey = "fake-key",
            models = listOf(mGood, mBasicOnly, mExpired, mBelowFloor, mSmallOutput, mUnknownCtx, mSmallCtx, mNoProgConsent, mPaid),
        )
        val orProv = ProviderSetting.OpenAI(
            name = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            apiKey = "fake-or-key",
            models = listOf(mOpaque),
        )

        val settings = configureAgentRoutes(
            providers = listOf(prov, orProv),
            now = now,
            toolLevelByModel = mapOf(mBasicOnly.id to ToolCapabilityLevel.BASIC),
            toolVerifiedAtByModel = mapOf(mExpired.id to (now - TOOL_VERIFICATION_TTL_MS - 1_000L)),
            grantProgramming = setOf(mGood.id, mBasicOnly.id, mExpired.id, mBelowFloor.id, mSmallOutput.id, mUnknownCtx.id, mSmallCtx.id, mPaid.id, mOpaque.id),
        )

        val decision = settings.rankProgrammingRoutes(ProgrammingRankingRequest(now = now))
        assertEquals(listOf(mGood.id), decision.routes.map { it.model.id })

        val reasons = decision.blocked.associate { it.model.id to it.reason }
        assertEquals(RouteBlockReason.INSUFFICIENT_TOOL_LEVEL, reasons[mBasicOnly.id])
        assertEquals(RouteBlockReason.TOOL_VERIFICATION_EXPIRED, reasons[mExpired.id])
        assertEquals(RouteBlockReason.BELOW_CODE_QUALITY_FLOOR, reasons[mBelowFloor.id])
        assertEquals(RouteBlockReason.INSUFFICIENT_OUTPUT_TOKENS, reasons[mSmallOutput.id])
        assertEquals(RouteBlockReason.UNKNOWN_CONTEXT_FOR_REQUIREMENT, reasons[mUnknownCtx.id])
        assertEquals(RouteBlockReason.INSUFFICIENT_CONTEXT, reasons[mSmallCtx.id])
        assertEquals(RouteBlockReason.MISSING_CONSENT, reasons[mNoProgConsent.id])
        assertEquals(RouteBlockReason.PAID_OR_UNREADABLE_PRICE, reasons[mPaid.id])
        assertEquals(RouteBlockReason.POLLINATIONS_OR_OPAQUE_DISALLOWED, reasons[mOpaque.id])
    }

    @Test
    fun fastWeakRouteNeverBeatsStrongHealthyRouteAndInsufficientContextBlocksEvenHighScore() {
        val now = 1_800_100_000_000L
        val mFastWeaker = Model(modelId = "gemma/gemma-27b", displayName = "Fast 27B", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val mStrongHighCtx = Model(modelId = "qwen/qwen3-coder", displayName = "Qwen3 Coder 128k", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192, abilities = listOf(ModelAbility.REASONING))
        val mStrongerLowCtx = Model(modelId = "anthropic/claude-sonnet-4", displayName = "Sonnet 64k", chatSupported = true, contextLength = 65_536, maxOutputTokens = 8_192)

        val pFast = ProviderSetting.OpenAI(name = "Fast", baseUrl = "https://fast.test/v1", apiKey = "k1", models = listOf(mFastWeaker))
        val pCoder = ProviderSetting.OpenAI(name = "Coder", baseUrl = "https://coder.test/v1", apiKey = "k2", models = listOf(mStrongHighCtx))
        val pSonnet = ProviderSetting.OpenAI(name = "Sonnet", baseUrl = "https://sonnet.test/v1", apiKey = "k3", models = listOf(mStrongerLowCtx))

        var settings = configureAgentRoutes(listOf(pFast, pCoder, pSonnet), now = now)
        // Give mFastWeaker blazing 120ms latency vs 4_000ms for mStrongHighCtx.
        val fastCred = pFast.resolvedCredentials().single()
        val coderCred = pCoder.resolvedCredentials().single()
        val sonnetCred = pSonnet.resolvedCredentials().single()
        repeat(4) { i ->
            settings = settings.recordRouteObservation(
                FreeRoute(fastCred.provider, mFastWeaker, credentialId = fastCred.credentialId),
                RouteObservation(succeeded = true, durationMs = 120L, meaningfulTtftMs = 120L, totalLatencyMs = 200L, mode = TelemetryMode.PROGRAMMING),
                now = now + i * 1_000L,
            ).recordRouteObservation(
                FreeRoute(coderCred.provider, mStrongHighCtx, credentialId = coderCred.credentialId),
                RouteObservation(succeeded = true, durationMs = 4_000L, meaningfulTtftMs = 4_000L, totalLatencyMs = 6_000L, mode = TelemetryMode.PROGRAMMING),
                now = now + i * 1_000L,
            ).recordRouteObservation(
                FreeRoute(sonnetCred.provider, mStrongerLowCtx, credentialId = sonnetCred.credentialId),
                RouteObservation(succeeded = true, durationMs = 3_000L, meaningfulTtftMs = 3_000L, totalLatencyMs = 5_000L, mode = TelemetryMode.PROGRAMMING),
                now = now + i * 1_000L,
            )
        }

        // Standard 32k requirement: strong coding models beat fast weaker 27B despite 30x faster latency!
        val standard = settings.rankProgrammingRoutes(ProgrammingRankingRequest(now = now + 10_000L))
        assertTrue(standard.primary!!.route.model.id in setOf(mStrongHighCtx.id, mStrongerLowCtx.id))
        assertEquals(mFastWeaker.id, standard.rankedMain.last().route.model.id)
        assertTrue(standard.primary!!.breakdown.speedScore <= 3.5)

        // When requiredContextTokens = 96k, mStrongerLowCtx (64k, codingScore 92) is HARD-BLOCKED even with highest quality score!
        val largeCtx = settings.rankProgrammingRoutes(
            ProgrammingRankingRequest(requiredContextTokens = 96_000, now = now + 10_000L),
        )
        assertEquals(mStrongHighCtx.id, largeCtx.primary!!.route.model.id)
        assertTrue(
            largeCtx.blocked.any { it.model.id == mStrongerLowCtx.id && it.reason == RouteBlockReason.INSUFFICIENT_CONTEXT },
        )
    }

    @Test
    fun mainModelAndSmallModelAreSeparatedAndOpenCodeConfigRespectsBoth() {
        val now = 1_800_200_000_000L
        val mHeavyStrong = Model(modelId = "deepseek/deepseek-r1", displayName = "DeepSeek R1", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val mFastEligible = Model(modelId = "google/gemini-2.5-flash", displayName = "Gemini Flash", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val p1 = ProviderSetting.OpenAI(name = "Deep", baseUrl = "https://deep.test/v1", apiKey = "k1", models = listOf(mHeavyStrong))
        val p2 = ProviderSetting.OpenAI(name = "Flash", baseUrl = "https://flash.test/v1", apiKey = "k2", models = listOf(mFastEligible))

        var settings = configureAgentRoutes(listOf(p1, p2), now = now)
        val c1 = p1.resolvedCredentials().single()
        val c2 = p2.resolvedCredentials().single()
        repeat(3) { i ->
            settings = settings.recordRouteObservation(
                FreeRoute(c1.provider, mHeavyStrong, credentialId = c1.credentialId),
                RouteObservation(succeeded = true, durationMs = 3_800L, meaningfulTtftMs = 3_800L, mode = TelemetryMode.PROGRAMMING),
                now = now + i * 1_000L,
            ).recordRouteObservation(
                FreeRoute(c2.provider, mFastEligible, credentialId = c2.credentialId),
                RouteObservation(succeeded = true, durationMs = 240L, meaningfulTtftMs = 240L, mode = TelemetryMode.PROGRAMMING),
                now = now + i * 1_000L,
            )
        }

        val decision = settings.rankProgrammingRoutes(ProgrammingRankingRequest(now = now + 5_000L))
        // Primary = strongest coding model; smallModel = faster eligible coding model!
        val primary = requireNotNull(decision.primary)
        val small = requireNotNull(decision.smallModel)
        assertEquals(mHeavyStrong.id, primary.route.model.id)
        assertEquals(mFastEligible.id, small.route.model.id)
        assertNotEquals(primary.route.model.id, small.route.model.id)

        // OpenCodeConfig serializes distinct model and small_model and rejects unregistered small_model.
        val openCodeModels = decision.routes.map {
            OpenCodeModel(it.model.id.toString(), it.model.displayName, it.model.contextLength, it.model.maxOutputTokens)
        }
        val cfg = Json.parseToJsonElement(
            OpenCodeConfig.content(
                "http://127.0.0.1:45555/v1",
                openCodeModels,
                smallModelId = decision.smallModelRoute!!.model.id.toString(),
            ),
        ).jsonObject
        assertEquals("ren/${mHeavyStrong.id}", cfg["model"]!!.jsonPrimitive.content)
        assertEquals("ren/${mFastEligible.id}", cfg["small_model"]!!.jsonPrimitive.content)
        assertThrows(IllegalArgumentException::class.java) {
            OpenCodeConfig.content("http://127.0.0.1:45555/v1", openCodeModels, smallModelId = "unapproved-id")
        }

        // In PINNED mode, smallModel MUST stay pinned to the same model.
        val pinned = settings.rankProgrammingRoutes(
            ProgrammingRankingRequest(
                selectionMode = ModelSelectionMode.PINNED,
                preferredModelId = mHeavyStrong.id,
                now = now + 5_000L,
            ),
        )
        assertEquals(mHeavyStrong.id, pinned.primary!!.route.model.id)
        assertEquals(mHeavyStrong.id, pinned.smallModel!!.route.model.id)
    }

    @Test
    fun quotaPressureAndToolFailuresDegradeProgrammingScore() {
        val now = 500_000_000L
        val mA = Model(modelId = "qwen/qwen3-coder", displayName = "Coder A", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val mB = Model(modelId = "qwen/qwen3-coder", displayName = "Coder B", chatSupported = true, contextLength = 131_072, maxOutputTokens = 8_192)
        val pA = ProviderSetting.OpenAI(name = "PA", baseUrl = "https://pa.test/v1", apiKey = "ka", models = listOf(mA))
        val pB = ProviderSetting.OpenAI(name = "PB", baseUrl = "https://pb.test/v1", apiKey = "kb", models = listOf(mB))

        var settings = configureAgentRoutes(listOf(pA, pB), now = now)
        val cA = pA.resolvedCredentials().single()
        val cB = pB.resolvedCredentials().single()

        // Route A suffers tool failures and tight quota pressure; Route B is healthy.
        settings = settings.recordRouteObservation(
            FreeRoute(cA.provider, mA, credentialId = cA.credentialId),
            RouteObservation(
                succeeded = false,
                durationMs = 500L,
                failureClass = FailureClass.INVALID_TOOL_CALL,
                mode = TelemetryMode.PROGRAMMING,
                responseMetadata = ProviderResponseMetadata(
                    httpStatus = 200,
                    rateLimit = RateLimitInfo(remainingRequests = 1L, limitRequests = 50L, resetRequestsMs = 300_000L),
                ),
            ),
            now = now - 60_000L, // Past short 15s cooldown so still eligible, but telemetry & quota pressure remain!
        ).recordRouteObservation(
            FreeRoute(cB.provider, mB, credentialId = cB.credentialId),
            RouteObservation(succeeded = true, durationMs = 800L, meaningfulTtftMs = 800L, mode = TelemetryMode.PROGRAMMING),
            now = now - 10_000L,
        )

        val decision = settings.rankProgrammingRoutes(ProgrammingRankingRequest(now = now))
        assertEquals(mB.id, decision.primary!!.route.model.id)
        val bA = decision.rankedMain.first { it.route.model.id == mA.id }.breakdown
        val bB = decision.rankedMain.first { it.route.model.id == mB.id }.breakdown
        assertTrue(bA.toolScore < bB.toolScore)
        assertTrue(bA.quotaPressurePenalty > bB.quotaPressurePenalty)
    }
}
