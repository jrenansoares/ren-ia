package br.com.projetoia.app.ui.pages.chat

/** What voice mode should do with a finished reply. */
enum class VoiceSpeechDecision {
    /** Speak it and wait for playback to actually finish. */
    Speak,

    /** No TTS available: tell the user clearly; the text reply still stands. */
    ShowUnavailable,

    /** Nothing readable; stay silent without an error. */
    Skip,
}

fun voiceSpeechDecision(ttsAvailable: Boolean, readableText: String): VoiceSpeechDecision = when {
    readableText.isBlank() -> VoiceSpeechDecision.Skip
    !ttsAvailable -> VoiceSpeechDecision.ShowUnavailable
    else -> VoiceSpeechDecision.Speak
}

/**
 * Tracks one spoken reply from `speak()` to the end of playback.
 *
 * Playback starts asynchronously, so "not speaking" right after `speak()`
 * does not mean the reply was spoken — waiting only for that returns
 * instantly, the session reopens the microphone and the reply is never
 * heard. Completion requires observing speaking first, then not speaking.
 */
class VoiceSpeechWait {
    enum class Phase { WaitingStart, Speaking, Done, Failed }

    var phase: Phase = Phase.WaitingStart
        private set
    var failure: String? = null
        private set

    val isFinished: Boolean get() = phase == Phase.Done || phase == Phase.Failed

    fun onState(speaking: Boolean, error: String?): Phase {
        if (isFinished) return phase
        if (error != null) {
            failure = error
            phase = Phase.Failed
            return phase
        }
        phase = when (phase) {
            Phase.WaitingStart -> if (speaking) Phase.Speaking else Phase.WaitingStart
            Phase.Speaking -> if (speaking) Phase.Speaking else Phase.Done
            Phase.Done, Phase.Failed -> phase
        }
        return phase
    }
}
