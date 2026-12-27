package br.com.projetoia.app.ui.pages.chat

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import android.speech.SpeechRecognizer
import me.rerere.ai.ui.UIMessagePart
import me.rerere.asr.ASRController
import me.rerere.asr.ASRProviderSetting
import me.rerere.asr.providers.AndroidSystemASRController
import me.rerere.asr.providers.DashScopeASRController
import me.rerere.asr.providers.OpenAIRealtimeASRController
import me.rerere.asr.providers.VolcengineASRController
import br.com.projetoia.app.R
import br.com.projetoia.app.data.datastore.DEFAULT_STARTER_MODEL_ID
import br.com.projetoia.app.data.datastore.Settings
import br.com.projetoia.app.data.datastore.findModelById
import br.com.projetoia.app.data.datastore.getSelectedASRProvider
import br.com.projetoia.app.data.datastore.getSelectedTTSProvider
import br.com.projetoia.app.ui.components.ui.permission.PermissionManager
import br.com.projetoia.app.ui.components.ui.permission.PermissionRecordAudio
import br.com.projetoia.app.ui.components.ui.permission.rememberPermissionState
import br.com.projetoia.app.ui.context.LocalASRState
import br.com.projetoia.app.ui.context.LocalTTSState
import br.com.projetoia.app.ui.context.LocalToaster
import br.com.projetoia.app.utils.extractQuotedContentAsText
import br.com.projetoia.app.utils.removeBracketedContent
import br.com.projetoia.app.utils.stripMarkdown
import okhttp3.OkHttpClient
import org.koin.compose.koinInject

/** Lives above adaptive drawer branches, so resizing does not recreate the voice session. */
@Composable
fun rememberVoiceModeStarter(vm: ChatVM, settings: Settings): () -> Unit {
    val context = LocalContext.current.applicationContext
    val client = koinInject<OkHttpClient>()
    val asr = LocalASRState.current
    val tts = LocalTTSState.current
    val toaster = LocalToaster.current
    val permission = rememberPermissionState(PermissionRecordAudio)
    PermissionManager(permission)
    val voice = vm.voiceSession
    val state by voice.state.collectAsStateWithLifecycle()
    val provider = settings.getSelectedASRProvider()
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(voice, lifecycleOwner, provider, settings.getSelectedTTSProvider()) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) voice.stop()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            voice.stop()
        }
    }

    val start: () -> Unit = {
        val cloudVadProvider = provider?.takeIf { it.supportsServerVadVoiceMode }
        val nativeAsrAvailable = SpeechRecognizer.isRecognitionAvailable(context)
        val hasUsableModel = vm.currentChatModel.value != null || settings.findModelById(DEFAULT_STARTER_MODEL_ID) != null
        val blocked = when {
            cloudVadProvider == null && !nativeAsrAvailable -> context.getString(R.string.chat_page_voice_configure_asr)
            !hasUsableModel -> context.getString(R.string.chat_page_voice_select_model)
            asr.state.value.isRecording -> context.getString(R.string.chat_page_voice_finish_dictation)
            vm.messageQueue.value.paused && vm.messageQueue.value.messages.isNotEmpty() ->
                context.getString(R.string.chat_page_voice_resume_queue)
            vm.conversation.value.currentMessages.any { message ->
                message.parts.any { it is UIMessagePart.Tool && it.isPending }
            } -> context.getString(R.string.chat_page_voice_pending_tools)
            else -> null
        }
        when {
            blocked != null -> toaster.show(message = blocked)
            !permission.allRequiredPermissionsGranted -> permission.requestPermissions()
            else -> {
                if (!tts.isAvailable.value) {
                    toaster.show(message = context.getString(R.string.chat_page_voice_tts_unavailable))
                }
                voice.start(
                createAsr = { createVoiceAsr(context, client, cloudVadProvider) },
                speak = { reply ->
                    var text = reply
                    if (settings.displaySetting.ttsOnlyReadQuoted) {
                        text = text.extractQuotedContentAsText() ?: text
                    }
                    if (settings.displaySetting.ttsOnlyReadOutsideBrackets) {
                        text = text.removeBracketedContent() ?: text
                    }
                    // tts.speak() strips markdown itself; stripping twice would turn decoded
                    // entities like &lt;tag&gt; into real tags and drop them.
                    when (voiceSpeechDecision(tts.isAvailable.value, text.stripMarkdown())) {
                        VoiceSpeechDecision.Skip -> Unit
                        VoiceSpeechDecision.ShowUnavailable ->
                            toaster.show(message = context.getString(R.string.chat_page_voice_tts_unavailable))
                        VoiceSpeechDecision.Speak -> {
                            tts.speak(text)
                            // Playback starts asynchronously: "not speaking" right after
                            // speak() is not completion. Wait until speaking is observed
                            // and then ends; on error/timeout, tell the user and keep the
                            // conversation going with the text reply.
                            val wait = VoiceSpeechWait()
                            val finished = withTimeoutOrNull(600_000) {
                                combine(tts.isSpeaking, tts.error) { speaking, error ->
                                    wait.onState(speaking, error)
                                }.first { wait.isFinished }
                            }
                            if (finished == null || wait.phase == VoiceSpeechWait.Phase.Failed) {
                                tts.stop()
                                toaster.show(message = context.getString(R.string.chat_page_voice_tts_failed))
                            }
                        }
                    }
                },
                stopSpeaking = tts::stop,
                listenWhileReplying = settings.displaySetting.voiceModeListenWhileReplying,
                )
            }
        }
    }

    if (state.isActive) {
        val view = LocalView.current
        DisposableEffect(view) {
            val previous = view.keepScreenOn
            view.keepScreenOn = true
            onDispose { view.keepScreenOn = previous }
        }
    }
    return start
}

private fun createVoiceAsr(context: Context, client: OkHttpClient, provider: ASRProviderSetting?): ASRController {
    val delegate: ASRController = when (provider) {
        is ASRProviderSetting.OpenAIRealtime -> {
            check(provider.apiKey.isNotBlank()) { context.getString(R.string.chat_page_voice_configure_key) }
            OpenAIRealtimeASRController(context, client, provider)
        }
        is ASRProviderSetting.DashScope -> {
            check(provider.apiKey.isNotBlank()) { context.getString(R.string.chat_page_voice_configure_key) }
            DashScopeASRController(context, client, provider)
        }
        is ASRProviderSetting.Volcengine -> {
            check(provider.apiKey.isNotBlank()) { context.getString(R.string.chat_page_voice_configure_key) }
            VolcengineASRController(context, client, provider)
        }
        else -> AndroidSystemASRController(context)
    }
    val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        .build()
    return object : ASRController by delegate {
        override fun start(onTranscriptChange: (String) -> Unit) {
            check(audioManager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                "Unable to acquire audio focus for the microphone. Try again later."
            }
            delegate.start(onTranscriptChange)
        }

        override fun dispose() {
            try {
                delegate.dispose()
            } finally {
                audioManager.abandonAudioFocusRequest(focus)
            }
        }
    }
}
