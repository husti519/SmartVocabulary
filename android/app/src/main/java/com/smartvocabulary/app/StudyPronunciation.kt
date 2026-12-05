package com.smartvocabulary.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale

internal enum class VoiceStatus { Loading, Ready, Unavailable }

internal class StudyPronunciation(context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var closed = false
    private var nextId = 0
    private var activeUtterance: String? = null
    var status by mutableStateOf(VoiceStatus.Loading)
        private set
    var playbackFailed by mutableStateOf(false)
        private set

    private val engine = TextToSpeech(context) { result ->
        main.post { finishInitialization(result) }
    }

    private fun finishInitialization(result: Int) {
        if (closed) return
        if (result != TextToSpeech.SUCCESS ||
            (engine.setLanguage(Locale.US) < TextToSpeech.LANG_AVAILABLE &&
                engine.setLanguage(Locale.ENGLISH) < TextToSpeech.LANG_AVAILABLE)
        ) {
            status = VoiceStatus.Unavailable
            return
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) = Unit

            override fun onDone(utteranceId: String) {
                finishUtterance(utteranceId, failed = false)
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun onError(utteranceId: String) {
                finishUtterance(utteranceId, failed = true)
            }
        })
        status = VoiceStatus.Ready
    }

    fun speak(word: String) {
        if (closed || status != VoiceStatus.Ready || word.isBlank()) return
        val utteranceId = "study-${++nextId}"
        activeUtterance = utteranceId
        playbackFailed = false
        if (engine.speak(word.trim(), TextToSpeech.QUEUE_FLUSH, null, utteranceId) == TextToSpeech.ERROR) {
            finishUtterance(utteranceId, failed = true)
        }
    }

    private fun finishUtterance(utteranceId: String, failed: Boolean) {
        main.post {
            if (!closed && activeUtterance == utteranceId) {
                activeUtterance = null
                playbackFailed = failed
            }
        }
    }

    fun stop() {
        activeUtterance = null
        playbackFailed = false
        if (!closed && status == VoiceStatus.Ready) engine.stop()
    }

    fun close() {
        stop()
        closed = true
        engine.shutdown()
    }
}
