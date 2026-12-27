package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.FreeRouterSettings
import br.com.projetoia.app.data.datastore.Settings
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderResponseMetadata
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.RateLimitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase2Slice2ChatRankingTest {
    private fun routeSetup(
        providers: List<ProviderSetting>,
        now: Long = 1_000_000L,
    ): Settings {
        val allModels = providers.flatMap { it.models }
        var settings = Settings(
            providers = providers,
            freeRouter = FreeRouterSettings(
                enabled = true,
                selectionMode = ModelSelectionMode.AUTO,
            ),
        )
        providers.forEach { provider ->
            settings = settings.withProviderTrust(provider, chat = true)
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
                            credentialId = cred.credentialId,
                        ),
                    )
                }
            }
        }
        return settings
    }

    private fun Settings.withTtftSamples(
        provider: ProviderSetting,
        model: Model,
        ttftSamplesMs: List<Long>,
        bucket: InputSizeBucket = InputSizeBucket.SHORT,
        now: Long = 1_000_000L,
    ): Settings {
        val cred = provider.resolvedCredentials().single()
        val route = FreeRoute(cred.provider, model, credentialId = cred.credentialId)
        var s = this
        ttftSamplesMs.forEachIndexed { idx, ttft ->
            s = s.recordRouteObservation(
                route,
                RouteObservation(
                    succeeded = true,
                    durationMs = ttft,
                    meaningfulTtftMs = ttft,
                    totalLatencyMs = ttft + 300L,
                    mode = TelemetryMode.CHAT,
                    inputBucket = bucket,
                ),
                now = now + idx * 1_000L,
            )
        }
        return s
    }

    @Test
    fun amongComparableRoutesLowestPredictedTtftP75WinsRegardlessOfLegacyProviderOrder() {
        val now = 10_000_000L
        val mSlow = Model(modelId = "meta-llama/llama-3.3-70b-instruct", displayName = "Slow 70B", chatSupported = true)
        val mFast = Model(modelId = "meta-llama/llama-3.3-70b-instruct", displayName = "Fast 70B", chatSupported = true)
        // Slow is on Google (legacy priority 0); Fast is on Groq (legacy priority 3).
        val pGoogle = ProviderSetting.Google(name = "Google", apiKey = "fake-google-key", models = listOf(mSlow))
        val pGroq = ProviderSetting.OpenAI(name = "Groq", baseUrl = "https://api.groq.com/openai/v1", apiKey = "fake-groq-key", models = listOf(mFast))

        val settings = routeSetup(listOf(pGoogle, pGroq), now)
            .withTtftSamples(pGoogle, mSlow, listOf(2_200L, 2_500L, 2_800L, 2_400L), now = now)
            .withTtftSamples(pGroq, mFast, listOf(280L, 310L, 290L, 300L), now = now)

        val decision = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "Oi, qual a capital do Brasil?",
                selectionMode = ModelSelectionMode.AUTO,
                now = now + 10_000L,
                explorationRoll = 0.9,
            ),
        )
        assertEquals(ChatRequestComplexity.SIMPLE, decision.complexity)
        assertEquals(mFast.id, decision.selected!!.route.model.id)
        assertEquals(AutoSelectionReason.FASTEST_MEASURED, decision.selected!!.reason)
        assertTrue(decision.ranked[0].breakdown.predictedTtftP75Ms < decision.ranked[1].breakdown.predictedTtftP75Ms)
    }

    @Test
    fun fastWeakRouteWinsSimpleChatButCannotWinComplexRequestOverStrongRoute() {
        val now = 20_000_000L
        val mFastWeak = Model(modelId = "meta-llama/llama-3.1-8b-instant", displayName = "Fast 8B", chatSupported = true)
        val mStrong = Model(modelId = "deepseek/deepseek-r1", displayName = "DeepSeek R1", chatSupported = true)
        val pFast = ProviderSetting.OpenAI(name = "FastAPI", baseUrl = "https://fast.test/v1", apiKey = "fake-key-1", models = listOf(mFastWeak))
        val pStrong = ProviderSetting.OpenAI(name = "StrongAPI", baseUrl = "https://strong.test/v1", apiKey = "fake-key-2", models = listOf(mStrong))

        val settings = routeSetup(listOf(pFast, pStrong), now)
            .withTtftSamples(pFast, mFastWeak, listOf(180L, 200L, 190L, 210L), now = now)
            .withTtftSamples(pStrong, mStrong, listOf(2_800L, 3_000L, 2_900L, 3_100L), now = now)

        // Simple chat -> fast route wins clearly on TTFT.
        val simpleDecision = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "Bom dia!",
                selectionMode = ModelSelectionMode.AUTO,
                now = now + 10_000L,
                explorationRoll = 0.9,
            ),
        )
        assertEquals(ChatRequestComplexity.SIMPLE, simpleDecision.complexity)
        assertEquals(mFastWeak.id, simpleDecision.selected!!.route.model.id)

        // Complex request -> quality floor (70) blocks fast weak (50) from winning; strong (85) wins.
        val complexDecision = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "Faça uma análise profunda da arquitetura distribuída, trade-offs de concorrência e deadlock neste algoritmo.",
                selectionMode = ModelSelectionMode.AUTO,
                now = now + 10_000L,
                explorationRoll = 0.9,
            ),
        )
        assertEquals(ChatRequestComplexity.COMPLEX, complexDecision.complexity)
        assertEquals(CHAT_COMPLEX_QUALITY_FLOOR, complexDecision.qualityFloor)
        assertEquals(mStrong.id, complexDecision.selected!!.route.model.id)
        assertEquals(AutoSelectionReason.BEST_FOR_COMPLEX, complexDecision.selected!!.reason)
        assertTrue(complexDecision.ranked[0].breakdown.meetsQualityFloor)
        assertFalse(complexDecision.ranked[1].breakdown.meetsQualityFloor)

        // User quality override can elevate the fast model if the user explicitly overrides its quality.
        val overridden = settings.withModelQualityOverride(mFastWeak.id, chatQuality = 88, now = now)
        val overriddenDecision = overridden.rankChatRoutes(
            ChatRankingRequest(
                task = "Faça uma análise profunda da arquitetura distribuída e trade-offs de concorrência.",
                selectionMode = ModelSelectionMode.AUTO,
                now = now + 10_000L,
                explorationRoll = 0.9,
            ),
        )
        assertEquals(mFastWeak.id, overriddenDecision.selected!!.route.model.id)
        assertTrue(overriddenDecision.selected!!.breakdown.qualityPrior.isUserOverride)
    }

    @Test
    fun quotaPressureReliabilityAndUncertaintyInfluenceRanking() {
        val now = 30_000_000L
        val mPressured = Model(modelId = "meta-llama/llama-3.3-70b-instruct", displayName = "Pressured", chatSupported = true)
        val mHealthy = Model(modelId = "meta-llama/llama-3.3-70b-instruct", displayName = "Healthy", chatSupported = true)
        val mCold = Model(modelId = "meta-llama/llama-3.3-70b-instruct", displayName = "Cold", chatSupported = true)
        val p1 = ProviderSetting.OpenAI(name = "P1", baseUrl = "https://p1.test/v1", apiKey = "k1", models = listOf(mPressured))
        val p2 = ProviderSetting.OpenAI(name = "P2", baseUrl = "https://p2.test/v1", apiKey = "k2", models = listOf(mHealthy))
        val p3 = ProviderSetting.OpenAI(name = "P3", baseUrl = "https://p3.test/v1", apiKey = "k3", models = listOf(mCold))

        var settings = routeSetup(listOf(p1, p2, p3), now)
            .withTtftSamples(p1, mPressured, listOf(400L, 420L, 410L), now = now)
            .withTtftSamples(p2, mHealthy, listOf(450L, 460L, 455L), now = now)

        // Put P1 under severe quota pressure (1 request remaining out of 100, reset in 5 min).
        val cred1 = p1.resolvedCredentials().single()
        settings = settings.recordRouteObservation(
            FreeRoute(cred1.provider, mPressured, credentialId = cred1.credentialId),
            RouteObservation(
                succeeded = true,
                durationMs = 400L,
                meaningfulTtftMs = 400L,
                responseMetadata = ProviderResponseMetadata(
                    httpStatus = 200,
                    rateLimit = RateLimitInfo(remainingRequests = 1L, limitRequests = 100L, resetRequestsMs = 300_000L),
                ),
            ),
            now = now + 5_000L,
        )

        val decision = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "Oi",
                selectionMode = ModelSelectionMode.AUTO,
                now = now + 10_000L,
                explorationRoll = 0.9,
            ),
        )
        assertEquals(mHealthy.id, decision.selected!!.route.model.id)
        val pressuredBreakdown = decision.ranked.first { it.route.model.id == mPressured.id }.breakdown
        val healthyBreakdown = decision.ranked.first { it.route.model.id == mHealthy.id }.breakdown
        val coldBreakdown = decision.ranked.first { it.route.model.id == mCold.id }.breakdown
        assertTrue(pressuredBreakdown.quotaPressurePenalty >= 12.0)
        assertEquals(0.0, healthyBreakdown.quotaPressurePenalty, 0.001)
        assertTrue("Cold route must have higher uncertainty penalty", coldBreakdown.uncertaintyPenalty > healthyBreakdown.uncertaintyPenalty)
    }

    @Test
    fun hysteresisAndPreferenceBonusStabilizeChoicesWithoutViolatingPinnedOrComplexFloors() {
        val now = 40_000_000L
        val mA = Model(modelId = "meta-llama/llama-3.3-70b-instruct", displayName = "Model A", chatSupported = true)
        val mB = Model(modelId = "meta-llama/llama-3.3-70b-instruct", displayName = "Model B", chatSupported = true)
        val pA = ProviderSetting.OpenAI(name = "PA", baseUrl = "https://pa.test/v1", apiKey = "ka", models = listOf(mA))
        val pB = ProviderSetting.OpenAI(name = "PB", baseUrl = "https://pb.test/v1", apiKey = "kb", models = listOf(mB))

        // B is slightly faster than A (550ms vs 750ms).
        val settings = routeSetup(listOf(pA, pB), now)
            .withTtftSamples(pA, mA, listOf(750L, 760L, 740L), now = now)
            .withTtftSamples(pB, mB, listOf(550L, 560L, 540L), now = now)

        // New conversation: B wins cleanly.
        val newConv = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "Olá",
                selectionMode = ModelSelectionMode.AUTO,
                isNewConversation = true,
                now = now + 5_000L,
                explorationRoll = 0.9,
            ),
        )
        assertEquals(mB.id, newConv.selected!!.route.model.id)

        // Continuing conversation where A was just used: hysteresis keeps A stable.
        val continued = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "E depois?",
                selectionMode = ModelSelectionMode.AUTO,
                isNewConversation = false,
                lastConversationModelId = mA.id,
                now = now + 5_000L,
                explorationRoll = 0.9,
            ),
        )
        assertEquals(mA.id, continued.selected!!.route.model.id)
        assertEquals(AutoSelectionReason.CONVERSATION_CONTINUITY, continued.selected!!.reason)
        assertTrue(continued.selected!!.breakdown.hysteresisBonus > 0.0)

        // Preference bonus in PREFERRED mode favors A even in a new conversation.
        val preferred = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "Olá",
                selectionMode = ModelSelectionMode.PREFERRED,
                preferredModelId = mA.id,
                isNewConversation = true,
                now = now + 5_000L,
                explorationRoll = 0.9,
            ),
        )
        assertEquals(mA.id, preferred.selected!!.route.model.id)
        assertEquals(AutoSelectionReason.USER_PREFERRED, preferred.selected!!.reason)
        assertTrue(preferred.selected!!.breakdown.preferenceBonus > 0.0)

        // PINNED mode blocks every other route strictly.
        val pinned = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "Olá",
                selectionMode = ModelSelectionMode.PINNED,
                preferredModelId = mA.id,
                isNewConversation = true,
                now = now + 5_000L,
                explorationRoll = 0.01,
            ),
        )
        assertEquals(listOf(mA.id), pinned.ranked.map { it.route.model.id })
        assertFalse(pinned.explorationApplied)
        assertTrue(pinned.blocked.any { it.model.id == mB.id && it.reason == RouteBlockReason.NOT_PINNED_MODEL })
    }

    @Test
    fun fivePercentExplorationRunsOnlyInNewSimpleAutoConversations() {
        val now = 50_000_000L
        val mLeader = Model(modelId = "meta-llama/llama-3.3-70b-instruct", displayName = "Leader", chatSupported = true)
        val mAlt = Model(modelId = "meta-llama/llama-3.3-70b-instruct", displayName = "UnderSampled", chatSupported = true)
        val p1 = ProviderSetting.OpenAI(name = "P1", baseUrl = "https://p1.test/v1", apiKey = "k1", models = listOf(mLeader))
        val p2 = ProviderSetting.OpenAI(name = "P2", baseUrl = "https://p2.test/v1", apiKey = "k2", models = listOf(mAlt))

        val settings = routeSetup(listOf(p1, p2), now)
            .withTtftSamples(p1, mLeader, listOf(300L, 320L, 310L, 305L, 315L), now = now)
        // mAlt has no TTFT samples yet -> high uncertainty, healthy.

        // Roll < 0.05 in new simple AUTO conversation -> triggers exploration.
        val explored = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "Oi",
                selectionMode = ModelSelectionMode.AUTO,
                isNewConversation = true,
                now = now + 10_000L,
                explorationRoll = 0.049,
            ),
        )
        assertTrue(explored.explorationApplied)
        assertEquals(mAlt.id, explored.selected!!.route.model.id)
        assertEquals(AutoSelectionReason.EXPLORATION, explored.selected!!.reason)
        // Leader remains right behind as #2 fallback.
        assertEquals(mLeader.id, explored.ranked[1].route.model.id)

        // Roll == 0.05 -> boundary does NOT explore.
        val noExploreAtBoundary = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "Oi",
                selectionMode = ModelSelectionMode.AUTO,
                isNewConversation = true,
                now = now + 10_000L,
                explorationRoll = 0.05,
            ),
        )
        assertFalse(noExploreAtBoundary.explorationApplied)
        assertEquals(mLeader.id, noExploreAtBoundary.selected!!.route.model.id)

        // Ongoing conversation -> NEVER explores even with roll 0.0.
        val ongoing = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "Oi",
                selectionMode = ModelSelectionMode.AUTO,
                isNewConversation = false,
                now = now + 10_000L,
                explorationRoll = 0.0,
            ),
        )
        assertFalse(ongoing.explorationApplied)
        assertEquals(mLeader.id, ongoing.selected!!.route.model.id)

        // Complex request in new conversation -> NEVER explores even with roll 0.0.
        val complexNew = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "Analise a arquitetura distribuída e resolva o deadlock deste algoritmo.",
                selectionMode = ModelSelectionMode.AUTO,
                isNewConversation = true,
                now = now + 10_000L,
                explorationRoll = 0.0,
            ),
        )
        assertFalse(complexNew.explorationApplied)
        assertEquals(mLeader.id, complexNew.selected!!.route.model.id)

        // PREFERRED mode with explicit preferred model -> NEVER explores.
        val preferredNew = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "Oi",
                selectionMode = ModelSelectionMode.PREFERRED,
                preferredModelId = mLeader.id,
                isNewConversation = true,
                now = now + 10_000L,
                explorationRoll = 0.0,
            ),
        )
        assertFalse(preferredNew.explorationApplied)
        assertEquals(mLeader.id, preferredNew.selected!!.route.model.id)

        // Empirical 100-roll sweep confirms exact 5% exploration rate (5 out of 100).
        val exploredCount = (0 until 100).count { i ->
            settings.rankChatRoutes(
                ChatRankingRequest(
                    task = "Oi",
                    selectionMode = ModelSelectionMode.AUTO,
                    isNewConversation = true,
                    now = now + 10_000L,
                    explorationRoll = i / 100.0,
                ),
            ).explorationApplied
        }
        assertEquals(5, exploredCount)
        assertNotEquals(mLeader.id, explored.selected!!.route.model.id)
    }

    @Test
    fun conversationAffinityLeadsSecondMessageEvenWhenAnotherRouteRanksFaster() {
        val now = 50_000_000L
        val mA = Model(modelId = "meta-llama/llama-3.3-70b-instruct", displayName = "Model A", chatSupported = true)
        val mB = Model(modelId = "meta-llama/llama-3.3-70b-instruct", displayName = "Model B", chatSupported = true)
        val pA = ProviderSetting.OpenAI(name = "PA", baseUrl = "https://pa.test/v1", apiKey = "ka", models = listOf(mA))
        val pB = ProviderSetting.OpenAI(name = "PB", baseUrl = "https://pb.test/v1", apiKey = "kb", models = listOf(mB))
        // B measured far faster: score alone would lead with B on message two.
        val settings = routeSetup(listOf(pA, pB), now)
            .withTtftSamples(pA, mA, listOf(4_000L, 4_100L, 3_900L), now = now)
            .withTtftSamples(pB, mB, listOf(300L, 320L, 280L), now = now)

        val second = settings.rankChatRoutes(
            ChatRankingRequest(
                task = "Qual modelo?",
                selectionMode = ModelSelectionMode.AUTO,
                isNewConversation = false,
                lastConversationModelId = mA.id,
                now = now + 5_000L,
                explorationRoll = 0.9,
            ),
        )
        assertEquals(mA.id, second.selected!!.route.model.id)
        assertEquals(AutoSelectionReason.CONVERSATION_CONTINUITY, second.selected!!.reason)
        // Failover pool still contains B right behind the affinity leader.
        assertEquals(mB.id, second.ranked[1].route.model.id)
    }
}
