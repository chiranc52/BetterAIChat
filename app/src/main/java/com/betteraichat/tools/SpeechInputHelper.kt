package com.betteraichat.tools

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

class SpeechInputHelper(context: Context) {

    private val recognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
    @Volatile private var isListening = false

    fun start(
        languageTag: String = "ta-IN",
        onPartial: (String) -> Unit,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        if (isListening) {
            onError("வாய்ஸ் ரெகக்னிஷன் ஏற்கனவே ஓடிக்கிட்டு இருக்கு, கொஞ்சம் வெயிட் பண்ணுங்க")
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            // தமிழ் (இந்தியா) + இங்கிலீஷ் (இந்தியா) சப்போர்ட்
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
            putExtra("android.speech.extra.EXTRA_ADDITIONAL_LANGUAGES", arrayOf("en-IN", "ta-IN"))
            // பேச ஆரம்பிக்கவும், நிறுத்தவும் கொஞ்சம் அதிக டைம் (Timeout fix)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 2000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}

            override fun onError(error: Int) {
                isListening = false
                onError(
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH -> "சரியா கேக்கல, மறுபடியும் சொல்லுங்க"
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "எதுவும் கேக்கல, கொஞ்சம் சத்தமா சொல்லுங்க"
                        SpeechRecognizer.ERROR_AUDIO -> "மைக் ஆடியோ பிஸியா இருக்கு (WakeWordService செக் பண்ணுங்க)"
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "மைக் (Microphone) பர்மிஷன் இல்ல"
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "நெட்வொர்க் எரர்"
                        else -> "வாய்ஸ் ரெகக்னிஷன் ஃபெயில் ஆயிடுச்சு ($error)"
                    }
                )
            }

            override fun onResults(results: Bundle?) {
                isListening = false
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                onFinal(text.orEmpty())
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                if (!text.isNullOrBlank()) onPartial(text)
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        try {
            recognizer.startListening(intent)
            isListening = true
        } catch (e: Exception) {
            isListening = false
            onError("வாய்ஸ் ரெகக்னிஷன் ஒர்க் ஆகல: ${e.message}")
        }
    }

    fun stop() {
        isListening = false
        runCatching { recognizer.stopListening() }
    }

    fun cancel() {
        isListening = false
        runCatching { recognizer.cancel() }
    }

    fun destroy() {
        isListening = false
        runCatching { recognizer.destroy() }
    }

    fun isActive(): Boolean = isListening
}
