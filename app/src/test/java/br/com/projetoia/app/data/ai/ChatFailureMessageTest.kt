package br.com.projetoia.app.data.ai

import java.io.IOException
import me.rerere.ai.provider.ProviderHttpException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatFailureMessageTest {
    private val rateLimited = ProviderHttpException(429, retryAfterMs = 45_000)

    @Test fun pinnedRateLimitIsExplainedAsPinned() {
        val failure = rateLimitFailure(rateLimited, ModelSelectionMode.PINNED, freeRouterEnabled = true)
        assertEquals(RateLimitContext.PINNED, failure?.context)
        assertEquals(45_000L, failure?.retryAfterMs)
    }

    @Test fun manualRateLimitWithRouterOffIsExplainedAsManual() {
        val failure = rateLimitFailure(rateLimited, ModelSelectionMode.PREFERRED, freeRouterEnabled = false)
        assertEquals(RateLimitContext.MANUAL_ROUTER_OFF, failure?.context)
    }

    @Test fun autoRateLimitWithEmptyPoolNamesBlockers() {
        val failure = rateLimitFailure(
            rateLimited,
            ModelSelectionMode.AUTO,
            freeRouterEnabled = true,
            automaticPoolBlockedReasons = listOf(
                RouteBlockReason.ROUTE_IN_COOLDOWN,
                RouteBlockReason.UNKNOWN_COST_NOT_AUTHORIZED,
                RouteBlockReason.PAID_OR_UNREADABLE_PRICE,
            ),
            automaticPoolWasEmpty = true,
        )
        assertEquals(RateLimitContext.AUTO_POOL_EMPTY, failure?.context)
        assertEquals(
            listOf(
                RouteBlockReason.UNKNOWN_COST_NOT_AUTHORIZED,
                RouteBlockReason.PAID_OR_UNREADABLE_PRICE,
                RouteBlockReason.ROUTE_IN_COOLDOWN,
            ),
            failure?.poolBlockReasons,
        )
    }

    @Test fun autoRateLimitWithPoolIsNoFailover() {
        val failure = rateLimitFailure(
            IllegalStateException("wrapped", rateLimited),
            ModelSelectionMode.AUTO,
            freeRouterEnabled = true,
            automaticPoolWasEmpty = false,
        )
        assertEquals(RateLimitContext.AUTO_NO_FAILOVER, failure?.context)
        assertEquals(45_000L, failure?.retryAfterMs)
    }

    @Test fun nonRateLimitFailureIsLeftAlone() {
        assertNull(rateLimitFailure(IOException("connection lost"), ModelSelectionMode.AUTO, true))
        assertNull(rateLimitFailure(ProviderHttpException(500), ModelSelectionMode.AUTO, true))
    }

    @Test fun exhaustedRoutesMessageNames429AndWait() {
        val message = exhaustedRoutesMessage(rateLimited, earliestRetryAfterMs = 30_500)
        assertTrue(message.contains("HTTP 429"))
        assertTrue(message.contains("31 segundos"))
        assertTrue(message.contains("Aguarde cerca de 31 segundos"))
    }

    @Test fun exhaustedRoutesMessageStaysGenericWithout429() {
        val message = exhaustedRoutesMessage(IOException("down"), earliestRetryAfterMs = null)
        assertTrue(message.contains("Nenhum modelo disponível"))
    }

    @Test fun retryAfterSecondsRoundsUp() {
        assertEquals(1L, retryAfterSeconds(1))
        assertEquals(45L, retryAfterSeconds(45_000))
        assertNull(retryAfterSeconds(0))
        assertNull(retryAfterSeconds(null))
    }
}
