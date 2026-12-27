package me.rerere.asr

/** Which system recognizer a retry should use. */
enum class AsrRecognizerKind { Online, OnDevice }

sealed interface AsrErrorDecision {
    /** Recreate the recognizer and keep listening in the same turn. */
    data class Retry(val attempt: Int, val delayMs: Long, val kind: AsrRecognizerKind) : AsrErrorDecision

    /** Surface the error; the voice session pauses. */
    data object Fail : AsrErrorDecision
}

/**
 * Pure retry decision for [android.speech.SpeechRecognizer] error codes.
 *
 * Transient service/network failures (notably 11, ERROR_SERVER_DISCONNECTED)
 * must not end a voice conversation: the recognizer is recreated — online
 * first, on-device as a later fallback when the device offers it — with a
 * bounded number of attempts so a dead service cannot loop forever.
 * Permission, audio-capture and unsupported-language errors are definitive.
 */
object AsrRetryPolicy {
    const val MAX_RETRIES = 3

    // SpeechRecognizer error codes, duplicated as ints so this stays JVM-testable.
    private const val ERROR_NETWORK = 1
    private const val ERROR_NETWORK_TIMEOUT = 2
    private const val ERROR_SERVER = 4
    private const val ERROR_RECOGNIZER_BUSY = 8
    private const val ERROR_TOO_MANY_REQUESTS = 10
    private const val ERROR_SERVER_DISCONNECTED = 11
    private const val ERROR_LANGUAGE_UNAVAILABLE = 13

    private val transientCodes = setOf(
        ERROR_NETWORK,
        ERROR_NETWORK_TIMEOUT,
        ERROR_SERVER,
        ERROR_RECOGNIZER_BUSY,
        ERROR_TOO_MANY_REQUESTS,
        ERROR_SERVER_DISCONNECTED,
        ERROR_LANGUAGE_UNAVAILABLE,
    )

    fun isTransient(errorCode: Int): Boolean = errorCode in transientCodes

    /**
     * @param retriesSoFar retries already performed for this turn (0 on first error).
     * @param onDeviceAvailable whether an on-device recognizer exists as fallback.
     */
    fun decide(errorCode: Int, retriesSoFar: Int, onDeviceAvailable: Boolean): AsrErrorDecision {
        if (!isTransient(errorCode) || retriesSoFar >= MAX_RETRIES) return AsrErrorDecision.Fail
        val attempt = retriesSoFar + 1
        // The default recognizer is already the online service; recreate it
        // fresh first, and only fall back to on-device on the last attempt.
        val kind = if (attempt >= MAX_RETRIES && onDeviceAvailable) {
            AsrRecognizerKind.OnDevice
        } else {
            AsrRecognizerKind.Online
        }
        val delayMs = when (attempt) {
            1 -> 400L
            2 -> 900L
            else -> 1_800L
        }
        return AsrErrorDecision.Retry(attempt, delayMs, kind)
    }
}
