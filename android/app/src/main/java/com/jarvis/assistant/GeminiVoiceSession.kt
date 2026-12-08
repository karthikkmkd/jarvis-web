package com.jarvis.assistant

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
    private var active = false
    private var replyStarted = false
    private var streamComplete = false
    private var utteranceNumber = 0
    private val handler = Handler(Looper.getMainLooper())
    private val gemini = GeminiVoiceClient()
    private val speechQueue = mutableListOf<String>()
    private val pendingText = StringBuilder()

    fun start() {
        active = true

        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            onError("Speech recognition is unavailable.")
            return
        }

        tts = TextToSpeech(context) { result ->
            handler.post {
                ttsReady = result == TextToSpeech.SUCCESS
                if (ttsReady) {
                    tts?.language = Locale.getDefault()
                    tts?.setOnUtteranceProgressListener(
                        object : UtteranceProgressListener() {
                            override fun onStart(id: String?) {}

                            override fun onDone(id: String?) {
                                if (id == "jarvis_stream_finished" && active) {
                                    replyStarted = false
                                    streamComplete = false
                                    onFinished()
                                    listenAgain()
                                }
                            }

                            override fun onError(id: String?) {
                                handler.post {
                                    if (active) onError("JARVIS speech playback failed.")
                                }
                            }
                        }
                    )
                    flushSpeechQueue()
                } else {
                    onError("Could not initialize JARVIS voice.")
                }
            }
        }

        recognizer = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer?.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                onStatus("JARVIS is listening. Speak now.")
            }

            override fun onBeginningOfSpeech() {
                onStatus("Hearing you...")
            }

            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                onStatus("Thinking...")
            }

            override fun onError(error: Int) {
                if (!active) return
                if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    onStatus("Still listening...")
                    handler.postDelayed({ listenAgain() }, 700)
                } else {
                    onStatus("Speech recognition error: $error. Retrying...")
                    handler.postDelayed({ listenAgain() }, 1500)
                }
            }

            override fun onResults(results: Bundle?) {
                val message = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()

                if (message.isNullOrBlank()) {
                    handler.postDelayed({ listenAgain() }, 500)
                } else {
                    sendToGemini(message)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        listenAgain()
    }

    private fun listenAgain() {
        if (!active || replyStarted || recognizer == null) return

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        }

        try {
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            onStatus("Restarting microphone...")
            handler.postDelayed({ listenAgain() }, 1000)
        }
    }

    private fun sendToGemini(message: String) {
        replyStarted = true
        streamComplete = false
        utteranceNumber = 0
        pendingText.clear()
        speechQueue.clear()
        onStatus("You: $message")

        val savedState = context.getSharedPreferences(
            "jarvis_auth", Context.MODE_PRIVATE
        ).getString("authState", null)

        if (savedState.isNullOrBlank()) {
            replyStarted = false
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

                if (!active) return@performActionWithFreshTokens

                if (exception != null || accessToken.isNullOrBlank()) {
                    replyStarted = false
                    onError("Authentication failed. Please login again.")
                    return@performActionWithFreshTokens
                }

                onStatus("JARVIS is thinking...")

                gemini.sendMessage(
                    accessToken,
                    message,
                    { chunk ->
                        handler.post {
                            if (active) receiveChunk(chunk)
                        }
                    },
                    {
                        handler.post {
                            if (active) finishStream()
                        }
                    },
                    { error ->
                        handler.post {
                            if (active) {
                                replyStarted = false
                                onError(error)
                                listenAgain()
                            }
                        }
                    }
                )
            }
        } catch (e: Exception) {
            replyStarted = false
            onError("Authentication error: ${e.message}")
        }
    }

    private fun receiveChunk(chunk: String) {
        pendingText.append(chunk)

        val text = pendingText.toString()
        val boundary = Regex("""[.!?](?:["')\\]]*)\\s+""")
        val matches = boundary.findAll(text).toList()

        if (matches.isNotEmpty()) {
            val last = matches.last()
            val sentence = text.substring(0, last.range.last + 1).trim()
            val remainder = text.substring(last.range.last + 1)

            if (sentence.isNotBlank()) {
                speechQueue.add(sentence)
                flushSpeechQueue()
            }

            pendingText.clear()
            pendingText.append(remainder)
        }

        onStatus("JARVIS is preparing its reply...")
    }

    private fun finishStream() {
        streamComplete = true
        val remaining = pendingText.toString().trim()
        if (remaining.isNotBlank()) speechQueue.add(remaining)
        pendingText.clear()
        flushSpeechQueue()

    }

    private fun flushSpeechQueue() {
        if (!ttsReady || !active) return

        while (speechQueue.isNotEmpty()) {
            val sentence = speechQueue.removeAt(0)
            utteranceNumber++
            tts?.speak(
                sentence,
                TextToSpeech.QUEUE_ADD,
                null,
                "jarvis_part_$utteranceNumber"
            )
        }

        if (streamComplete) {
            tts?.playSilentUtterance(
                1,
                TextToSpeech.QUEUE_ADD,
                "jarvis_stream_finished"
            )
            streamComplete = false
        }
    }

    fun stop() {
        active = false
        handler.removeCallbacksAndMessages(null)
        recognizer?.cancel()
        recognizer?.destroy()
        recognizer = null
        tts?.stop()
        tts?.shutdown()
        tts = null
        ttsReady = false
        speechQueue.clear()
        pendingText.clear()
    }
}
