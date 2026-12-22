package io.github.kabellosan.p3dj

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/** The talk button's ears and voice. Listening is done by the phone's own speech window, so Radio DJ never needs the microphone. */
class Talk(context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var ready = false
    private var after: (() -> Unit)? = null
    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { ready = it == TextToSpeech.SUCCESS }

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) = finish()
            @Deprecated("Deprecated in Java") override fun onError(id: String?) = finish()
            override fun onStop(id: String?, interrupted: Boolean) = finish()
        })
    }

    private fun finish() { main.post { main.removeCallbacksAndMessages(null); after.also { after = null }?.invoke() } }

    /** Says it, then carries on. Carries on anyway if the phone has no voice. */
    fun say(text: String, then: () -> Unit) {
        after = null
        main.removeCallbacksAndMessages(null)
        if (!ready) { then(); return }
        tts.language = Locale.forLanguageTag(language)
        after = then
        if (tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "answer") != TextToSpeech.SUCCESS) finish()
        else main.postDelayed({ finish() }, 25_000)
    }

    fun quiet() { after = null; main.removeCallbacksAndMessages(null); tts.stop() }
    fun close() { quiet(); tts.shutdown() }

    companion object {
        /** The language you talk in: the phone's, unless you switched. */
        var language: String
            get() = Spotify.pref("talkLanguage") ?: if (Locale.getDefault().language == "da") "da-DK" else "en-US"
            set(v) = Spotify.setPref("talkLanguage", v)

        fun listen(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, if (language == "da-DK") "Hvad har du lyst til at høre?" else "What do you feel like hearing?")
    }
}
