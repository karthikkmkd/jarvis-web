package com.jarvis.assistant

import android.content.Context
import android.content.Intent
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationService
import java.util.Locale

class GeminiVoiceSession(
    private val context: Context,
    private val authService: AuthorizationService,
    private val onStatus: (String) -> Unit,
    private val onFinished: () -> Unit,
    private val onError: (String) -> Unit
) {
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val gemini = GeminiVoiceClient()

    fun start() {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            onError("Speech recognition is unavailable on this device.")
            return
        }

        tts = TextToSpeech(context) { result ->
            ttsReady = result == TextToSpeech.SUCCESS
            if (ttsReady) {
                tts?.language = Locale.getDefault()
                tts?.setOnUtteranceProgressListener(
                    object : UtteranceProgressListener() {
                        override fun onStart(id: String?) {}

                        override fun onDone(id: String?) {
                            onFinished()
                        }

                        override fun onError(id: String?) {
                            onError("Could not play JARVIS voice reply.")
                        }
                    }
                )
            }
        }

        recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: android.os.Bundle?) {
                onStatus("JARVIS is listening. Speak now.")
            }

            override fun onBeginningOfSpeech() {
                onStatus("Hearing your question...")
            }

            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                onStatus("Processing your question...")
            }

            override fun onError(error: Int) {
                onError("Speech recognition error: $error")
            }

            override fun onResults(results: android.os.Bundle?) {
                val message = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()

                if (message.isNullOrBlank()) {
                    onError("I didn't catch that. Please try again.")
                } else {
                    sendToGemini(message)
                }
            }

            override fun onPartialResults(partialResults: android.os.Bundle?) {}
            override fun onEvent(eventType: Int, params: android.os.Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }

        recognizer?.startListening(intent)
    }

    private fun sendToGemini(message: String) {
        onStatus("You: $message")

        val savedState = context.getSharedPreferences(
            "jarvis_auth", Context.MODE_PRIVATE
        ).getString("authState", null)

        if (savedState.isNullOrBlank()) {
            onError("Please login to JARVIS again.")
            return
        }

        try {
            val authState = AuthState.jsonDeserialize(savedState)

            authState.performActionWithFreshTokens(authService) {
                    accessToken, _, exception ->

                context.getSharedPreferences(
                    "jarvis_auth", Context.MODE_PRIVATE
                ).edit()
                    .putString("authState", authState.jsonSerializeString())
                    .apply()

                if (exception != null || accessToken.isNullOrBlank()) {
                    onError("Authentication failed. Please login again.")
                    return@performActionWithFreshTokens
                }

                onStatus("Thinking...")

                gemini.sendMessage(
                    accessToken,
                    message,
                    { answer ->
                        onStatus("JARVIS: $answer")
                        if (ttsReady) {
                            tts?.speak(
                                answer,
                                TextToSpeech.QUEUE_FLUSH,
                                null,
                                "jarvis_reply"
                            )
                        } else {
                            onError("JARVIS voice is not ready.")
                        }
                    },
                    { error ->
                        onError(error)
                    }
                )
            }
        } catch (e: Exception) {
            onError("Authentication error: ${e.message}")
        }
    }

    fun stop() {
        recognizer?.cancel()
        recognizer?.destroy()
        recognizer = null
        tts?.stop()
        tts?.shutdown()
        tts = null
        ttsReady = false
    }
}
