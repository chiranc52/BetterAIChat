package com.betteraichat.skills.tools

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.betteraichat.skills.DeviceTool
import com.betteraichat.skills.ToolContext
import com.betteraichat.skills.intProp
import com.betteraichat.skills.schemaOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

class TranscribeAudioTool : DeviceTool {

    override val name = "transcribe_audio"
    override val description = "Record audio using the microphone and transcribe it to text (online speech recognition). Useful for meeting notes, dictation, and voice memos. duration is recording time in seconds (default 15, max 60). Requires microphone permission."
    override val readOnly = false
    override val parameters = schemaOf(
        "duration" to intProp("Recording duration in seconds, default 15, max 60"),
        required = emptyList()
    )

    override suspend fun execute(context: ToolContext, arguments: JsonObject): String {
        val duration = (arguments["duration"]?.jsonPrimitive?.content?.toIntOrNull() ?: 15).coerceIn(1, 60)
        val appContext = context.appContext
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return "ERROR: மைக் (Microphone) பர்மிஷன் இல்ல. செட்டிங்ஸ்ல போய் ஆடியோ பர்மிஷன் ஆன் பண்ணுங்க."
        }
        return withContext(Dispatchers.Main) {
            var recognizer: SpeechRecognizer? = null
            try {
                val result = CompletableDeferred<String>()
                recognizer = SpeechRecognizer.createSpeechRecognizer(appContext)
                val recognizerRef = recognizer
                val listener = object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onError(error: Int) {
                        val msg = when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH -> "சரியா கேக்கல, மறுபடியும் சொல்லுங்க"
                            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "நெட்வொர்க் எரர் (வாய்ஸ் ரெகக்னிஷனுக்கு நெட் வேணும்)"
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "எந்த வாய்ஸும் கேக்கல"
                            else -> "வாய்ஸ் ரெகக்னிஷன் ஃபெயில் ஆயிடுச்சு ($error)"
                        }
                        if (!result.isCompleted) result.complete("ERROR:$msg")
                    }
                    override fun onResults(results: Bundle?) {
                        val text = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                        if (!result.isCompleted) result.complete(text?.takeIf { it.isNotBlank() } ?: "ERROR:வாய்ஸ்ல இருந்து டெக்ஸ்ட் எடுக்க முடியல")
                    }
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                }
                recognizerRef.setRecognitionListener(listener)
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    // தமிழ் (இந்தியா)க்கு மாத்தியாச்சு. இங்கிலீஷ் வேணும்னா "en-IN"னு மாத்திக்கலாம்.
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ta-IN")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ta-IN")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, duration * 1000L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, duration * 1000L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1_000L)
                }
                try {
                    recognizerRef.startListening(intent)
                } catch (e: Exception) {
                    recognizerRef.destroy()
                    recognizer = null
                    return@withContext "ERROR:வாய்ஸ் ரெகக்னிஷன் ஒர்க் ஆகல: ${e.message}"
                }
                val text = withTimeoutOrNull((duration + 15) * 1000L) { result.await() }
                    ?: "ERROR:ரெக்கார்டிங் டைம் முடிஞ்சிருச்சு (Timeout)"
                recognizerRef.destroy()
                recognizer = null
                if (text.startsWith("ERROR:")) text else "ஆடியோ டெக்ஸ்ட்டா மாறியாச்சு (${duration}s): $text"
            } catch (e: kotlinx.coroutines.CancellationException) {
                recognizer?.destroy()
                throw e
            } catch (e: Exception) {
                recognizer?.destroy()
                "ERROR:ஆடியோவை டெக்ஸ்ட்டா மாத்த முடியல: ${e.message}"
            }
        }
    }
}
