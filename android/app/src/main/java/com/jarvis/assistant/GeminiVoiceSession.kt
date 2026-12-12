
package com.jarvis.assistant

import android.content.Context
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationService
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class GeminiVoiceSession(
    private val context: Context,
    private val authService: AuthorizationService,
    private val onStatus: (String) -> Unit,
    private val onFinished: () -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "GeminiVoiceSession"
        private const val TOKEN_URL =
            "https://4rnk558awb.execute-api.ap-southeast-2.amazonaws.com/prod/live-token"
        private const val WS_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContentConstrained"
        private const val INPUT_RATE = 16000
        private const val OUTPUT_RATE = 24000
        private const val FRAME_BYTES = 3200
        private const val SETUP_TIMEOUT_MS = 25000L
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val handler = Handler(Looper.getMainLooper())
    private val active = AtomicBoolean(false)
    private val ready = AtomicBoolean(false)
    private val playbackEpoch = AtomicInteger(0)
    private val micExecutor = Executors.newSingleThreadExecutor()
    private val playbackExecutor = Executors.newSingleThreadExecutor()

    private val setupTimeoutRunnable = Runnable {
        if (active.get() && !ready.get()) {
            Log.e(TAG, "Gemini setup timed out")
            fail("Gemini Live setup timed out. No setupComplete response was received.")
        }
    }

    @Volatile private var socket: WebSocket? = null
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var player: AudioTrack? = null
    @Volatile private var echoCanceler: AcousticEchoCanceler? = null
    @Volatile private var noiseSuppressor: NoiseSuppressor? = null
    @Volatile private var audioManager: AudioManager? = null
    @Volatile private var previousAudioMode = AudioManager.MODE_NORMAL
    @Volatile private var previousSpeakerState = false

    fun start() {
        if (!active.compareAndSet(false, true)) return
        Log.i(TAG, "Starting Gemini Live session")
        onStatus("Connecting to JARVIS Live...")
        getFreshAccessToken()
    }

    private fun getFreshAccessToken() {
        val saved = context.getSharedPreferences(
            "jarvis_auth", Context.MODE_PRIVATE
        ).getString("authState", null)

        if (saved.isNullOrBlank()) {
            fail("Please login to JARVIS again.")
            return
        }

        try {
            val state = AuthState.jsonDeserialize(saved)
            state.performActionWithFreshTokens(authService) { accessToken, _, exception ->
                context.getSharedPreferences(
                    "jarvis_auth", Context.MODE_PRIVATE
                ).edit().putString("authState", state.jsonSerializeString()).apply()

                if (!active.get()) return@performActionWithFreshTokens

                if (exception != null || accessToken.isNullOrBlank()) {
                    Log.e(TAG, "Access token refresh failed", exception)
                    fail("Authentication failed. Please login again.")
                    return@performActionWithFreshTokens
                }

                Log.i(TAG, "Access token refreshed")
                requestLiveToken(accessToken)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Authentication error", e)
            fail("Authentication error: ${e.message}")
        }
    }

    private fun requestLiveToken(accessToken: String) {
        Log.i(TAG, "Requesting Gemini Live token")

        val request = Request.Builder()
            .url(TOKEN_URL)
            .header("Authorization", "Bearer $accessToken")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.e(TAG, "Live token network request failed", e)
                fail("Live token network error: ${e.message}")
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!active.get()) return
                    val body = it.body?.string().orEmpty()

                    if (!it.isSuccessful) {
                        Log.e(TAG, "Live token HTTP ${it.code}: ${body.take(1000)}")
                        fail("Live token HTTP error: ${it.code} - ${body.take(300)}")
                        return
                    }

                    try {
                        val token = JSONObject(body).optString("token")
                        if (token.isBlank()) {
                            fail("JARVIS received an empty Live token.")
                        } else {
                            Log.i(TAG, "Live token received")
                            connectWebSocket(token)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Could not parse Live token response", e)
                        fail("Live token response error: ${e.message}")
                    }
                }
            }
        })
    }

    private fun connectWebSocket(token: String) {
        Log.i(TAG, "Connecting to Gemini Live WebSocket")

        val request = Request.Builder()
            .url(WS_URL)
            .header("Authorization", "Token $token")
            .build()

        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!active.get()) {
                    webSocket.close(1000, "Session stopped")
                    return
                }

                Log.i(TAG, "Gemini WebSocket opened; HTTP=${response.code}")
                Log.i(TAG, "Gemini response headers: ${response.headers}")

                val setup = JSONObject()
                    .put("setup", JSONObject().put(
                        "model", "models/gemini-3.8-live"
                    ))

                val setupJson = setup.toString()
                Log.i(TAG, "Sending Gemini setup: $setupJson")

                val sent = webSocket.send(setupJson)
                Log.i(
                    TAG,
                    "Gemini setup queued=$sent, queueSize=${webSocket.queueSize()}"
                )

                if (!sent) {
                    fail("Could not send Gemini Live setup message.")
                    return
                }

                handler.removeCallbacks(setupTimeoutRunnable)
                handler.postDelayed(setupTimeoutRunnable, SETUP_TIMEOUT_MS)
                postStatus("Setting up JARVIS voice...")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!active.get()) return

                Log.i(
                    TAG,
                    "Gemini TEXT frame (${text.length} chars): ${text.take(4000)}"
                )

                try {
                    handleServerMessage(JSONObject(text))
                } catch (e: Exception) {
                    Log.e(TAG, "Error processing Gemini text frame", e)
                }
            }

            override fun onMessage(
                webSocket: WebSocket,
                bytes: okio.ByteString
            ) {
                Log.w(
                    TAG,
                    "Gemini BINARY frame received: ${bytes.size} bytes"
                )
            }

            override fun onFailure(
                webSocket: WebSocket,
                t: Throwable,
                response: Response?
            ) {
                if (!active.get()) return

                val errorBody = try {
                    response?.body?.string().orEmpty()
                } catch (_: Exception) {
                    ""
                }

                Log.e(
                    TAG,
                    "Gemini WebSocket failure. HTTP=${response?.code}, body=${errorBody.take(1000)}",
                    t
                )

                val detail = if (errorBody.isNotBlank()) {
                    errorBody.take(300)
                } else {
                    t.message ?: "Unknown connection error"
                }

                fail("Gemini Live connection failed: $detail")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.w(TAG, "Gemini WebSocket closing. Code=$code, reason=$reason")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.w(TAG, "Gemini WebSocket closed. Code=$code, reason=$reason")
                if (active.get()) fail("Gemini Live disconnected: $reason")
            }
        })
    }

    private fun handleServerMessage(message: JSONObject) {
        if (message.has("error")) {
            val error = message.optJSONObject("error")
            val detail = error?.optString("message")
                ?: message.optString("error")
            Log.e(TAG, "Gemini server error: $detail")
            fail("Gemini rejected the session: $detail")
            return
        }

        if (message.has("setupComplete")) {
            handler.removeCallbacks(setupTimeoutRunnable)
            Log.i(TAG, "Gemini setupComplete received")
            startAudio()
            return
        }

        val content = message.optJSONObject("serverContent") ?: return

        if (content.optBoolean("interrupted")) {
            playbackEpoch.incrementAndGet()
            try {
                player?.pause()
                player?.flush()
                player?.play()
            } catch (e: Exception) {
                Log.w(TAG, "Could not flush audio playback", e)
            }
            postStatus("Listening. Go ahead.")
        }

        val modelTurn = content.optJSONObject("modelTurn")
        val parts = modelTurn?.optJSONArray("parts")

        if (parts != null) {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val inline = part.optJSONObject("inlineData")
                    ?: part.optJSONObject("inline_data")
                    ?: continue
                val encoded = inline.optString("data")
                if (encoded.isNotBlank()) playAudio(encoded)
            }
        }

        if (content.optBoolean("turnComplete")) {
            handler.post {
                if (active.get()) onFinished()
            }
        }
    }

    private fun startAudio() {
        if (!active.get() || !ready.compareAndSet(false, true)) return
        Log.i(TAG, "Starting microphone and speaker")

        try {
            val manager =
                context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

            audioManager = manager
            previousAudioMode = manager.mode
            previousSpeakerState = manager.isSpeakerphoneOn
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            manager.isSpeakerphoneOn = true

            val minInput = AudioRecord.getMinBufferSize(
                INPUT_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )

            if (minInput <= 0) {
                throw IllegalStateException("Microphone is unavailable")
            }

            val input = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(INPUT_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minInput, FRAME_BYTES * 2))
                .build()

            if (input.state != AudioRecord.STATE_INITIALIZED) {
                input.release()
                throw IllegalStateException("Could not initialize microphone")
            }

            recorder = input

            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(input.audioSessionId)
                echoCanceler?.enabled = true
            }

            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(input.audioSessionId)
                noiseSuppressor?.enabled = true
            }

            val minOutput = AudioTrack.getMinBufferSize(
                OUTPUT_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )

            if (minOutput <= 0) {
                throw IllegalStateException("Audio output is unavailable")
            }

            player = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(OUTPUT_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(minOutput, OUTPUT_RATE))
                .build()

            if (player?.state != AudioTrack.STATE_INITIALIZED) {
                throw IllegalStateException("Could not initialize speaker")
            }

            player?.play()
            input.startRecording()

            Log.i(TAG, "Audio started successfully")
            postStatus("JARVIS is listening. Speak naturally.")

            micExecutor.execute {
                streamMicrophone(input)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Audio startup failed", e)
            fail("Audio startup failed: ${e.message}")
        }
    }

    private fun streamMicrophone(input: AudioRecord) {
        val buffer = ByteArray(FRAME_BYTES)

        try {
            while (
                active.get() &&
                input.recordingState == AudioRecord.RECORDSTATE_RECORDING
            ) {
                val count = input.read(buffer, 0, buffer.size)
                if (count <= 0) continue

                val audio = Base64.encodeToString(
                    buffer.copyOf(count),
                    Base64.NO_WRAP
                )

                val packet = JSONObject()
                    .put(
                        "realtimeInput",
                        JSONObject().put(
                            "audio",
                            JSONObject()
                                .put("mimeType", "audio/pcm;rate=16000")
                                .put("data", audio)
                        )
                    )

                if (active.get()) socket?.send(packet.toString())
            }
        } catch (e: Exception) {
            Log.e(TAG, "Microphone streaming failed", e)
            if (active.get()) fail("Microphone streaming failed: ${e.message}")
        }
    }

    private fun playAudio(encoded: String) {
        val bytes = try {
            Base64.decode(encoded, Base64.DEFAULT)
        } catch (e: Exception) {
            Log.e(TAG, "Could not decode Gemini audio", e)
            return
        }

        val epoch = playbackEpoch.get()

        playbackExecutor.execute {
            if (!active.get() || epoch != playbackEpoch.get()) {
                return@execute
            }

            try {
                val track = player ?: return@execute
                var offset = 0

                while (
                    offset < bytes.size &&
                    active.get() &&
                    epoch == playbackEpoch.get()
                ) {
                    val written = track.write(
                        bytes,
                        offset,
                        bytes.size - offset,
                        AudioTrack.WRITE_BLOCKING
                    )
                    if (written <= 0) break
                    offset += written
                }
            } catch (e: Exception) {
                Log.w(TAG, "Audio playback error", e)
            }
        }
    }

    private fun postStatus(status: String) {
        handler.post {
            if (active.get()) onStatus(status)
        }
    }

    private fun fail(message: String) {
        if (!active.getAndSet(false)) return

        Log.e(TAG, "Session failed: $message")
        handler.removeCallbacks(setupTimeoutRunnable)
        handler.post { onError(message) }

        releaseAudio()
        socket?.cancel()
        socket = null
    }

    private fun releaseAudio() {
        ready.set(false)

        try {
            recorder?.stop()
        } catch (_: Exception) {
        }

        try {
            recorder?.release()
        } catch (_: Exception) {
        }

        recorder = null

        try {
            echoCanceler?.release()
        } catch (_: Exception) {
        }

        try {
            noiseSuppressor?.release()
        } catch (_: Exception) {
        }

        echoCanceler = null
        noiseSuppressor = null

        try {
            player?.pause()
            player?.flush()
            player?.release()
        } catch (_: Exception) {
        }

        player = null

        audioManager?.let {
            try {
                it.isSpeakerphoneOn = previousSpeakerState
                it.mode = previousAudioMode
            } catch (_: Exception) {
            }
        }

        audioManager = null
    }

    fun stop() {
        if (!active.getAndSet(false)) return

        Log.i(TAG, "Stopping Gemini Live session")
        handler.removeCallbacks(setupTimeoutRunnable)
        playbackEpoch.incrementAndGet()

        socket?.close(1000, "JARVIS session stopped")
        socket = null

        releaseAudio()
    }
}
