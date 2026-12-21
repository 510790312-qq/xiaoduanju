package app.iduanju.rss

import android.content.Context
import android.speech.tts.TextToSpeech
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.iduanju.music.AppAudioArbiter
import java.util.Locale

class RssSpeechController(context: Context) {
    private val app = context.applicationContext
    private var engine: TextToSpeech? = null
    private var pending = ""
    private var closed = false
    private var ready = false
    private var initializationFailed = false
    var playing by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    init {
        engine = TextToSpeech(app) { status ->
            if (closed) return@TextToSpeech
            ready = status == TextToSpeech.SUCCESS
            initializationFailed = !ready
            if (!ready) {
                if (playing || pending.isNotBlank()) error = "朗读引擎不可用"
                playing = false
                AppAudioArbiter.release(AppAudioArbiter.Owner.NOVEL_TTS)
            } else if (playing && pending.isNotBlank()) {
                speak(pending)
            }
        }
    }

    fun play(text: String) {
        val clean = text.trim()
        if (clean.isEmpty() || closed) {
            error = "没有可朗读的正文"
            return
        }
        if (initializationFailed) {
            error = "朗读引擎不可用"
            playing = false
            return
        }
        pending = clean
        playing = true
        error = null
        AppAudioArbiter.claim(AppAudioArbiter.Owner.NOVEL_TTS)
        if (ready) speak(clean)
    }

    fun pause() {
        pending = ""
        engine?.stop()
        if (playing) AppAudioArbiter.release(AppAudioArbiter.Owner.NOVEL_TTS)
        playing = false
    }

    fun stop() = pause()

    fun close() {
        if (closed) return
        pause()
        closed = true
        runCatching { engine?.shutdown() }
        engine = null
    }

    private fun speak(text: String) {
        val speech = engine ?: return
        if (speech.setLanguage(Locale.SIMPLIFIED_CHINESE) < 0) {
            error = "当前设备未安装中文语音"
            playing = false
            AppAudioArbiter.release(AppAudioArbiter.Owner.NOVEL_TTS)
            return
        }
        val max = TextToSpeech.getMaxSpeechInputLength().coerceAtLeast(1)
        text.chunked(max).forEachIndexed { index, part ->
            speech.speak(part, if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "rss:$index")
        }
    }
}
