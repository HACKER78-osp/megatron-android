package com.megatron.assistant.voice

import android.content.Context
import android.media.audiofx.BassBoost
import android.os.Bundle
import android.speech.tts.TextToSpeech
import java.util.Locale

class MegatronVoiceEngine(context: Context) : TextToSpeech.OnInitListener {
    private val tts = TextToSpeech(context, this)
    private var ready = false
    private var bassBoost: BassBoost? = null

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ready = true
            tts.setPitch(0.55f)       // Extremely deep masculine tone
            tts.setSpeechRate(0.88f)  // Measured authoritative cadence
            runCatching {
                bassBoost = BassBoost(0, 0).apply {
                    setStrength(750.toShort())
                    enabled = true
                }
            }
        }
    }

    fun speak(text: String, isHindi: Boolean) {
        if (!ready || text.isBlank()) return
        tts.language = if (isHindi) Locale("hi", "IN") else Locale("en", "IN")
        val params = Bundle()
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, "megatron_utt")
    }

    fun stop() {
        tts.stop()
    }

    fun shutdown() {
        bassBoost?.release()
        tts.shutdown()
    }
}
