package br.com.projetoia.app.data.ai

import br.com.projetoia.app.data.datastore.Settings
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertTrue
import org.junit.Test

class AnrRegressionTest {
    @Test
    fun bigUpgradeDataLookupsStayFastOnRepeat() {
        val providers = (1..20).map { p ->
            ProviderSetting.OpenAI(
                name = "Provider$p",
                baseUrl = "https://api$p.example.com/v1",
                apiKey = "key-$p",
                models = (1..300).map { m ->
                    Model(modelId = "model-$m", displayName = "model-$m", chatSupported = true, contextLength = 128_000)
                },
            )
        }
        val checks = providers.flatMap { p -> p.models.map { m ->
            ModelCheck(p.id, m.id, "fp", 1L, 1L, ModelCheckStatus.OK)
        } }
        val health = providers.flatMap { p -> p.models.map { m ->
            ModelRouteHealth(p.id, m.id, "fp")
        } }
        val settings = Settings(
            providers = providers,
            freeRouter = br.com.projetoia.app.data.datastore.FreeRouterSettings(
                modelChecks = checks,
                routeHealth = health,
            ),
        )
        fun time(label: String, block: () -> Any?) {
            val t0 = System.nanoTime()
            val r = block()
            println("BENCH $label ${(System.nanoTime() - t0) / 1_000_000}ms -> $r")
        }
        // Warm up JIT once, then measure like a recomposition on main.
        settings.evaluateAutomaticRoutes(RouteHardFilterSpec())
        time("evaluate") { settings.evaluateAutomaticRoutes(RouteHardFilterSpec()).eligible.size }
        time("rank") { settings.rankChatRoutes().ranked.size }
        val repeatStarted = System.nanoTime()
        time("connectionsCount") {
            providers.sumOf { p -> p.models.count { m ->
                settings.hasPassedModelCheck(p, m) && settings.catalogAllows(p, m) &&
                    (settings.routeHealth(p, m)?.cooldownUntil ?: 0) <= System.currentTimeMillis()
            } }
        }
        val repeatMs = (System.nanoTime() - repeatStarted) / 1_000_000
        // Before the fix this repeat pass cost ~5s on desktop (evaluate
        // 1.4s + Chaves count 3.9s) and ANR'd on device. Generous budget:
        // it only has to catch the quadratic coming back.
        assertTrue("repeat lookups took ${repeatMs}ms", repeatMs < 2_000)
    }
}
