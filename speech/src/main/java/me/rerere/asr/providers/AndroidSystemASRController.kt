package me.rerere.asr.providers

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.rerere.asr.ASRController
import me.rerere.asr.AsrErrorDecision
import me.rerere.asr.AsrRecognizerKind
import me.rerere.asr.AsrRetryPolicy
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.asr.ASRVoiceTurn
import java.util.Locale
import java.util.UUID

/**
 * Zero-key native Android [SpeechRecognizer] controller for hands-free voice calls.
 * Always interacts with [SpeechRecognizer] on the Android main thread as required by the platform.
 */
class AndroidSystemASRController(
    private val context: Context,
    private val languageTag: String = Locale.getDefault().toLanguageTag(),
) : ASRController {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val _state = MutableStateFlow(
        ASRState(isAvailable = SpeechRecognizer.isRecognitionAvailable(context))
    )
    override val state: StateFlow<ASRState> = _state.asStateFlow()

    private var recognizer: SpeechRecognizer? = null
    private var disposed = false
    private var retries = 0
    private var generation = 0
    private var pendingRetry: Runnable? = null
    private var turnId = UUID.randomUUID().toString()
    private var onTranscriptCallback: ((String) -> Unit)? = null

    override fun start(onTranscriptChange: (String) -> Unit) {
        onTranscriptCallback = onTranscriptChange
        turnId = UUID.randomUUID().toString()
        _state.value = ASRState(
            status = ASRStatus.Connecting,
            isAvailable = SpeechRecognizer.isRecognitionAvailable(context),
            voiceTurn = ASRVoiceTurn(),
        )
        retries = 0
        val gen = ++generation
        mainHandler.post {
            if (disposed || gen != generation) return@post
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                _state.update {
                    it.copy(
                        status = ASRStatus.Error,
                        errorMessage = "Reconhecimento de voz nativo do Android indisponível neste aparelho.",
                    )
                }
                return@post
            }
            startListeningAttempt(gen, AsrRecognizerKind.Online)
        }
    }

    private fun startListeningAttempt(gen: Int, kind: AsrRecognizerKind) {
        try {
            recognizer?.destroy()
            val sr = if (kind == AsrRecognizerKind.OnDevice &&
                Build.VERSION.SDK_INT >= 31 &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            ) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
            recognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    if (disposed) return
                    _state.update { it.copy(status = ASRStatus.Listening, errorMessage = null) }
                }

                override fun onBeginningOfSpeech() {
                    if (disposed) return
                    _state.update { it.copy(voiceTurn = it.voiceTurn.started(turnId)) }
                }

                override fun onRmsChanged(rmsdB: Float) {
                    if (disposed) return
                    val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    _state.update { current ->
                        current.copy(amplitudes = (current.amplitudes + normalized).takeLast(24))
                    }
                }

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    if (disposed) return
                    _state.update { it.copy(voiceTurn = it.voiceTurn.stopped(turnId)) }
                }

                override fun onError(error: Int) {
                    if (disposed) return
                    when (error) {
                        // Silence or no-match ends the turn cleanly with empty text so the call loop keeps listening.
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                            _state.update {
                                it.copy(
                                    voiceTurn = it.voiceTurn.stopped(turnId).completed(turnId, ""),
                                )
                            }
                        }
                        else -> onRecognizerError(gen, error)
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (disposed) return
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (text.isNotEmpty()) onTranscriptCallback?.invoke(text)
                    _state.update {
                        it.copy(
                            transcript = text,
                            voiceTurn = it.voiceTurn.stopped(turnId).completed(turnId, text),
                        )
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    if (disposed) return
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                    if (partial.isNotEmpty()) {
                        onTranscriptCallback?.invoke(partial)
                        _state.update {
                            it.copy(
                                transcript = partial,
                                voiceTurn = it.voiceTurn.started(turnId),
                            )
                        }
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(
                    RecognizerIntent.EXTRA_PREFER_OFFLINE,
                    kind == AsrRecognizerKind.OnDevice,
                )
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_800L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1_400L)
            }
            sr.startListening(intent)
        } catch (e: Exception) {
            _state.update {
                it.copy(
                    status = ASRStatus.Error,
                    errorMessage = e.message ?: "Falha ao iniciar o microfone do sistema.",
                )
            }
        }
    }

    private fun onRecognizerError(gen: Int, error: Int) {
        val current = _state.value
        // Speech already ended with text: deliver what was heard instead of
        // reopening the microphone and merging the next utterance into it.
        if (current.voiceTurn.speechEnded && current.transcript.isNotBlank()) {
            _state.update {
                it.copy(voiceTurn = it.voiceTurn.completed(turnId, it.transcript))
            }
            return
        }
        val onDeviceAvailable = Build.VERSION.SDK_INT >= 31 &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        when (val decision = AsrRetryPolicy.decide(error, retries, onDeviceAvailable)) {
            is AsrErrorDecision.Retry -> {
                retries = decision.attempt
                // Stay in Listening with no error so the session loop keeps
                // waiting instead of pausing the conversation.
                _state.update { it.copy(status = ASRStatus.Listening, errorMessage = null) }
                val retry = Runnable {
                    if (!disposed && gen == generation) {
                        startListeningAttempt(gen, decision.kind)
                    }
                }
                pendingRetry = retry
                mainHandler.postDelayed(retry, decision.delayMs)
            }
            AsrErrorDecision.Fail -> {
                _state.update {
                    it.copy(status = ASRStatus.Error, errorMessage = errorMessageFor(error))
                }
            }
        }
    }

    override fun pauseCapture() {
        mainHandler.post {
            runCatching { recognizer?.stopListening() }
        }
    }

    override fun stop() {
        generation++
        pendingRetry?.let(mainHandler::removeCallbacks)
        pendingRetry = null
        mainHandler.post {
            runCatching { recognizer?.cancel() }
            _state.update { it.copy(status = ASRStatus.Idle) }
        }
    }

    override fun dispose() {
        disposed = true
        generation++
        pendingRetry?.let(mainHandler::removeCallbacks)
        pendingRetry = null
        mainHandler.post {
            runCatching { recognizer?.cancel() }
            runCatching { recognizer?.destroy() }
            recognizer = null
        }
    }

    private fun errorMessageFor(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "Erro ao capturar áudio do microfone."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Permissão de microfone necessária para o modo voz."
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Sem conexão para reconhecimento de voz."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Reconhecimento de voz ocupado; tente novamente."
        SpeechRecognizer.ERROR_SERVER,
        10, // ERROR_TOO_MANY_REQUESTS
        11, // ERROR_SERVER_DISCONNECTED
        -> "Serviço de reconhecimento de voz temporariamente indisponível."
        12 -> "Idioma não suportado pelo reconhecimento de voz do aparelho."
        13 -> "Idioma indisponível no reconhecimento de voz do aparelho."
        else -> "Falha no reconhecimento de voz (código $code)."
    }
}
