package br.com.projetoia.app.ui.pages.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSpeechTest {
    @Test fun `available tts speaks readable reply`() {
        assertEquals(VoiceSpeechDecision.Speak, voiceSpeechDecision(true, "Olá"))
    }

    @Test fun `unavailable tts is shown instead of silent text only`() {
        assertEquals(VoiceSpeechDecision.ShowUnavailable, voiceSpeechDecision(false, "Olá"))
    }

    @Test fun `blank reply is skipped without error`() {
        assertEquals(VoiceSpeechDecision.Skip, voiceSpeechDecision(true, "  "))
        assertEquals(VoiceSpeechDecision.Skip, voiceSpeechDecision(false, ""))
    }

    @Test fun `not speaking before playback starts is not completion`() {
        val wait = VoiceSpeechWait()
        assertEquals(VoiceSpeechWait.Phase.WaitingStart, wait.onState(speaking = false, error = null))
        assertFalse(wait.isFinished)
        assertEquals(VoiceSpeechWait.Phase.Speaking, wait.onState(speaking = true, error = null))
        assertFalse(wait.isFinished)
        assertEquals(VoiceSpeechWait.Phase.Done, wait.onState(speaking = false, error = null))
        assertTrue(wait.isFinished)
    }

    @Test fun `tts error fails the wait with its message`() {
        val wait = VoiceSpeechWait()
        wait.onState(speaking = false, error = null)
        assertEquals(VoiceSpeechWait.Phase.Failed, wait.onState(speaking = false, error = "engine down"))
        assertEquals("engine down", wait.failure)
        assertTrue(wait.isFinished)
    }
}
