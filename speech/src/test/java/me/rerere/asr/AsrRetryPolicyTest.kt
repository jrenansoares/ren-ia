package me.rerere.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AsrRetryPolicyTest {
    @Test fun `server disconnected is transient and retries online first`() {
        assertTrue(AsrRetryPolicy.isTransient(11))
        val decision = AsrRetryPolicy.decide(11, retriesSoFar = 0, onDeviceAvailable = true)
        assertEquals(AsrErrorDecision.Retry(1, 400L, AsrRecognizerKind.Online), decision)
    }

    @Test fun `network server busy and rate limit errors are transient`() {
        listOf(1, 2, 4, 8, 10, 13).forEach { code ->
            assertTrue("code $code", AsrRetryPolicy.isTransient(code))
        }
    }

    @Test fun `permission audio client and unsupported language are definitive`() {
        listOf(3, 5, 9, 12).forEach { code ->
            assertFalse("code $code", AsrRetryPolicy.isTransient(code))
            assertEquals(
                AsrErrorDecision.Fail,
                AsrRetryPolicy.decide(code, retriesSoFar = 0, onDeviceAvailable = true),
            )
        }
    }

    @Test fun `retries are bounded and last attempt falls back on device`() {
        assertEquals(
            AsrErrorDecision.Retry(2, 900L, AsrRecognizerKind.Online),
            AsrRetryPolicy.decide(11, retriesSoFar = 1, onDeviceAvailable = true),
        )
        assertEquals(
            AsrErrorDecision.Retry(3, 1_800L, AsrRecognizerKind.OnDevice),
            AsrRetryPolicy.decide(11, retriesSoFar = 2, onDeviceAvailable = true),
        )
        assertEquals(
            AsrErrorDecision.Fail,
            AsrRetryPolicy.decide(11, retriesSoFar = 3, onDeviceAvailable = true),
        )
    }

    @Test fun `without on device recognizer every retry stays online`() {
        assertEquals(
            AsrErrorDecision.Retry(3, 1_800L, AsrRecognizerKind.Online),
            AsrRetryPolicy.decide(11, retriesSoFar = 2, onDeviceAvailable = false),
        )
    }
}
