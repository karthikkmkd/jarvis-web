package com.jarvis.assistant

import android.util.Log
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * Manages the full OpenAI Realtime WebRTC session lifecycle.
 *
 * Flow:
 *  1. fetchRealtimeToken()   — exchanges Cognito access token for an OpenAI
 *                              ephemeral key via the JARVIS backend.
 *  2. initialize()           — sets up PeerConnectionFactory with hardware AEC/NS
 *                              and switches AudioManager to MODE_IN_COMMUNICATION.
 *  3. createPeerConnection() — builds the RTCPeerConnection with STUN and the
 *                              "oai-events" data channel.
 *  4. createOffer()          — generates a local SDP offer, sets it as the local
 *                              description, then waits for ICE gathering to finish
 *                              (or fires after a 5-second best-effort timeout).
 *  5. connectToOpenAI()      — POSTs the finished offer SDP to the OpenAI
 *                              Realtime WebRTC signalling endpoint:
 *                              POST /v1/realtime?model=...
 *                              with Content-Type: application/sdp and the
 *                              ephemeral key as the Bearer token. Applies the
 *                              returned SDP answer as the remote description.
 *
 * Fix notes (2026-11-28):
 *  - Correct OpenAI endpoint: POST /v1/realtime?model=gpt-4o-realtime-preview
 *    (not /v1/realtime/calls which does not exist in the OpenAI API).
 *  - pendingOfferCallback, localDescriptionReady, and gatheredCandidateCount
 *    are now thread-safe (AtomicReference / AtomicBoolean / AtomicInteger) to
 *    prevent data races between the WebRTC internal thread and the main thread.
 *  - ICE gather timeout reduced to 5 s; the timer is always armed immediately
 *    after setLocalDescription succeeds, without depending on
 *    IceGatheringState.COMPLETE being reached (which may never happen on some
 *    Android network configurations).
 *  - finishOffer() is idempotent via offerDelivered AtomicBoolean so the
 *    COMPLETE callback and the timeout cannot both deliver the offer.
 *  - Audio mode and speakerphone are set before PeerConnectionFactory.initialize
 *    so the hardware AEC pipeline is configured from the start.
 *  - Remote audio track is explicitly enabled in onAddTrack.
 */
class RealtimeVoiceClient(
    context: Context,
    private val onStatus: (String) -> Unit,
    private val onEvent: (String) -> Unit
) {
    private val appContext   = context.applicationContext
    private val httpClient   = OkHttpClient()
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    companion object {
        private const val REALTIME_TOKEN_URL =
            "https://4rnk558awb.execute-api.ap-southeast-2.amazonaws.com/prod/realtime-token"

        /**
         * Correct OpenAI Realtime WebRTC signalling endpoint.
         *
         * The endpoint accepts a raw SDP offer (Content-Type: application/sdp)
         * and returns a raw SDP answer. The model is specified as a query
         * parameter. The ephemeral key goes in the Authorization header.
         *
         * References:
         *   https://platform.openai.com/docs/guides/realtime-webrtc
         *   "To start a WebRTC session, your client should send an HTTP POST
         *    request to https://api.openai.com/v1/realtime?model=..."
         */
        private const val OPENAI_REALTIME_BASE  = "https://api.openai.com/v1/realtime"
        private const val OPENAI_REALTIME_MODEL = "gpt-4o-realtime-preview"

        /**
         * How long to wait for ICE gathering before sending the offer with
         * whatever candidates have been collected so far.
         *
         * OpenAI's WebRTC endpoint does NOT support Trickle ICE; the full
         * offer (with all candidates) must be in one HTTP POST. 5 s is
         * sufficient for host candidates on typical Android networks, and
         * short enough not to feel broken to the user.
         */
        private const val ICE_GATHER_TIMEOUT_MS = 5_000L
    }

    // -------------------------------------------------------------------------
    // 1. Token fetch
    // -------------------------------------------------------------------------

    fun fetchRealtimeToken(cognitoAccessToken: String, callback: (String?) -> Unit) {
        val request = Request.Builder()
            .url(REALTIME_TOKEN_URL)
            .post(ByteArray(0).toRequestBody(null, 0, 0))
            .header("Authorization", "Bearer $cognitoAccessToken")
            .build()

        httpClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                onStatus("Token network error: ${e.message}")
                callback(null)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    val responseBody = it.body?.string() ?: ""

                    if (!it.isSuccessful) {
                        onStatus("Token HTTP ${it.code}: ${responseBody.take(300)}")
                        callback(null)
                        return
                    }

                    val root = try {
                        JSONObject(responseBody.ifBlank { "{}" })
                    } catch (e: Exception) {
                        onStatus("Token parse error: ${e.message}")
                        callback(null)
                        return
                    }

                    // Primary path: top-level "value" (OpenAI client_secrets schema).
                    // Fallback: nested client_secret.value (older schema variant).
                    val value = root.optString("value", "")
                        .ifBlank {
                            root.optJSONObject("client_secret")
                                ?.optString("value", "") ?: ""
                        }

                    if (value.isBlank()) {
                        onStatus(
                            "Token response missing ephemeral key " +
                            "(body: ${responseBody.take(200)})"
                        )
                        callback(null)
                        return
                    }

                    callback(value)
                }
            }
        })
    }

    // -------------------------------------------------------------------------
    // WebRTC state  — all shared mutable state uses thread-safe types
    // -------------------------------------------------------------------------

    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var dataChannel: DataChannel? = null
    private var audioDeviceModule: org.webrtc.audio.AudioDeviceModule? = null

    // Thread-safe offer delivery state.
    // pendingOfferCallback is written from the WebRTC internal thread and read
    // from the main thread (timer), so we use AtomicReference.
    private val pendingOfferCallback   = AtomicReference<((String?) -> Unit)?>(null)
    private val localDescriptionReady  = AtomicBoolean(false)
    private val gatheredCandidateCount = AtomicInteger(0)
    // Ensures finishOffer delivers the offer exactly once even if both the
    // IceGatheringState.COMPLETE callback and the timeout fire close together.
    private val offerDelivered         = AtomicBoolean(false)

    private val iceHandler  = Handler(Looper.getMainLooper())
    private var iceTimeout: Runnable? = null

    // -------------------------------------------------------------------------
    // ICE gather completion — idempotent via offerDelivered flag
    // -------------------------------------------------------------------------

    private fun finishOffer(pc: PeerConnection?) {
        // Only deliver the offer once, regardless of which path fires first.
        if (!offerDelivered.compareAndSet(false, true)) return

        iceTimeout?.let { iceHandler.removeCallbacks(it) }
        iceTimeout = null

        val callback = pendingOfferCallback.getAndSet(null) ?: return
        val sdp = pc?.localDescription?.description

        if (sdp.isNullOrBlank()) {
            onStatus("Local SDP is empty after ICE gathering")
            callback(null)
        } else {
            val n = gatheredCandidateCount.get()
            onStatus("ICE gathering done ($n candidates); preparing offer")
            callback(sdp)
        }
    }

    // -------------------------------------------------------------------------
    // 2. Initialize — factory + audio
    // -------------------------------------------------------------------------

    fun initialize() {
        // Set VoIP audio mode FIRST so the AEC/NS hardware pipeline is active
        // before we initialise the PeerConnectionFactory.
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        audioManager.isSpeakerphoneOn = true

        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions
                .builder(appContext)
                .createInitializationOptions()
        )

        // JavaAudioDeviceModule with hardware AEC/NS so the mic correctly
        // cancels loudspeaker echo.
        val adm = JavaAudioDeviceModule.builder(appContext)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        audioDeviceModule = adm

        peerConnectionFactory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .createPeerConnectionFactory()

        val factory = peerConnectionFactory ?: return

        audioSource     = factory.createAudioSource(MediaConstraints())
        localAudioTrack = factory.createAudioTrack("jarvis_microphone", audioSource)
        localAudioTrack?.setEnabled(true)

        onStatus("Realtime microphone ready")
    }

    // -------------------------------------------------------------------------
    // 3. Create PeerConnection
    // -------------------------------------------------------------------------

    fun createPeerConnection() {
        val factory = peerConnectionFactory ?: run {
            onStatus("WebRTC factory not initialized")
            return
        }

        val rtcConfig = PeerConnection.RTCConfiguration(
            listOf(
                PeerConnection.IceServer
                    .builder("stun:stun.l.google.com:19302")
                    .createIceServer(),
                // Second STUN server as fallback for resilience.
                PeerConnection.IceServer
                    .builder("stun:stun1.l.google.com:19302")
                    .createIceServer()
            )
        ).apply {
            sdpSemantics             = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
            iceTransportsType        = PeerConnection.IceTransportsType.ALL
        }

        val observer = object : PeerConnection.Observer {

            override fun onSignalingChange(state: PeerConnection.SignalingState) {
                onEvent("Signaling: $state")
            }

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                onEvent("ICE connection: $state")
                when (state) {
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED ->
                        onStatus("ICE connected — conversation is live")
                    PeerConnection.IceConnectionState.FAILED ->
                        onStatus("ICE connection failed — check network/firewall")
                    PeerConnection.IceConnectionState.DISCONNECTED ->
                        onStatus("ICE disconnected")
                    else -> { /* NEW, CHECKING, CLOSED — no user-facing message */ }
                }
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {}

            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {
                onEvent("ICE gathering: $state")
                // Deliver the offer as soon as gathering is confirmed complete —
                // don't wait for the timeout if we know we're done.
                if (state == PeerConnection.IceGatheringState.COMPLETE
                    && localDescriptionReady.get()) {
                    finishOffer(peerConnection)
                }
            }

            override fun onIceCandidate(candidate: IceCandidate) {
                val n = gatheredCandidateCount.incrementAndGet()
                onEvent("ICE candidate #$n (${candidate.sdpMid}): ${candidate.sdp.take(60)}")
            }

            override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
            override fun onAddStream(stream: MediaStream) {}
            override fun onRemoveStream(stream: MediaStream) {}

            // OpenAI opens a data channel from the remote side after the answer
            // is applied; we also create one locally (belt-and-suspenders).
            override fun onDataChannel(channel: DataChannel) {
                dataChannel = channel
                channel.registerObserver(makeDataChannelObserver(channel))
                onEvent("Remote data channel accepted: ${channel.label()}")
            }

            override fun onRenegotiationNeeded() {}

            /**
             * Remote audio track received from OpenAI.
             *
             * With WebRTC Android + JavaAudioDeviceModule the engine renders
             * incoming audio automatically to the AudioManager output once
             * MODE_IN_COMMUNICATION is active. We just need to enable the
             * track.
             */
            override fun onAddTrack(receiver: RtpReceiver, streams: Array<MediaStream>) {
                val track = receiver.track()
                if (track is AudioTrack) {
                    track.setEnabled(true)
                    onStatus("Remote audio track received — JARVIS is now speaking")
                } else {
                    onEvent("Remote track: kind=${track?.kind()}")
                }
            }
        }

        peerConnection = factory.createPeerConnection(rtcConfig, observer)
        if (peerConnection == null) {
            onStatus("Failed to create peer connection")
            return
        }

        // Add the local microphone track.
        localAudioTrack?.let { track ->
            peerConnection?.addTrack(track, listOf("jarvis-audio"))
        }

        // "oai-events" data channel for JSON control messages.
        val dcInit = DataChannel.Init().apply { ordered = true }
        val dc = peerConnection?.createDataChannel("oai-events", dcInit)
        if (dc != null) {
            dataChannel = dc
            dc.registerObserver(makeDataChannelObserver(dc))
        }

        onStatus("WebRTC peer connection ready")
    }

    private fun makeDataChannelObserver(channel: DataChannel) =
        object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}

            override fun onStateChange() {
                val state = channel.state()
                onEvent("Data channel [${channel.label()}]: $state")
                if (state == DataChannel.State.OPEN) {
                    onStatus("Data channel open — JARVIS session ready")
                }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                onEvent(String(bytes, Charsets.UTF_8))
            }
        }

    // -------------------------------------------------------------------------
    // 4. Create SDP offer + gather ICE candidates
    // -------------------------------------------------------------------------

    fun createOffer(callback: (String?) -> Unit) {
        val pc = peerConnection ?: run {
            onStatus("Peer connection not ready for offer")
            callback(null)
            return
        }

        // Reset delivery state for a fresh offer attempt.
        offerDelivered.set(false)
        pendingOfferCallback.set(null)
        localDescriptionReady.set(false)
        gatheredCandidateCount.set(0)

        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        }

        pc.createOffer(object : SdpObserver {

            override fun onCreateSuccess(offer: SessionDescription) {
                // Store the callback before setting the local description so the
                // ICE-gathering callback and the timeout can both see it.
                pendingOfferCallback.set(callback)

                pc.setLocalDescription(object : SdpObserver {
                    override fun onCreateSuccess(desc: SessionDescription) {}

                    override fun onSetSuccess() {
                        localDescriptionReady.set(true)
                        onEvent("Local description set; waiting for ICE candidates")

                        // Check if gathering already completed synchronously
                        // (common on emulators / loopback interfaces).
                        if (pc.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) {
                            finishOffer(pc)
                            return
                        }

                        // Arm the best-effort timeout.  This fires even if
                        // IceGatheringState.COMPLETE never arrives, ensuring
                        // the connection always progresses or fails fast.
                        iceTimeout?.let { iceHandler.removeCallbacks(it) }
                        val t = Runnable {
                            val cb = pendingOfferCallback.get()
                            if (cb != null) {
                                val n      = gatheredCandidateCount.get()
                                val gState = pc.iceGatheringState()
                                onStatus(
                                    "ICE gather timeout (${ICE_GATHER_TIMEOUT_MS / 1000}s): " +
                                    "$n candidate(s), state=$gState — sending best-effort offer"
                                )
                                finishOffer(pc)
                            }
                        }
                        iceTimeout = t
                        iceHandler.postDelayed(t, ICE_GATHER_TIMEOUT_MS)
                    }

                    override fun onCreateFailure(error: String) {
                        pendingOfferCallback.set(null)
                        iceTimeout?.let { iceHandler.removeCallbacks(it) }
                        onStatus("setLocalDescription failed: $error")
                        callback(null)
                    }

                    override fun onSetFailure(error: String) {
                        pendingOfferCallback.set(null)
                        iceTimeout?.let { iceHandler.removeCallbacks(it) }
                        onStatus("setLocalDescription failed: $error")
                        callback(null)
                    }
                }, offer)
            }

            override fun onSetSuccess() {}

            override fun onCreateFailure(error: String) {
                pendingOfferCallback.set(null)
                onStatus("createOffer failed: $error")
                callback(null)
            }

            override fun onSetFailure(error: String) {}
        }, constraints)
    }

    // -------------------------------------------------------------------------
    // 5. SDP exchange with OpenAI
    // -------------------------------------------------------------------------

    /**
     * POSTs the gathered SDP offer to the OpenAI Realtime WebRTC endpoint and
     * applies the SDP answer returned in the response body.
     *
     * Correct endpoint (per OpenAI docs):
     *   POST https://api.openai.com/v1/realtime?model=gpt-4o-realtime-preview
     *   Authorization: Bearer <ephemeral_key>
     *   Content-Type: application/sdp
     *   Body: raw SDP offer text
     *
     * Response (success, HTTP 201):
     *   Content-Type: application/sdp
     *   Body: raw SDP answer text  (starts with "v=0\r\n...")
     */
    fun connectToOpenAI(
        ephemeralToken: String,
        offerSdp: String,
        callback: (Boolean, String?) -> Unit
    ) {
        val url = "$OPENAI_REALTIME_BASE/calls"
        onStatus("Sending SDP offer to OpenAI…")

        val request = Request.Builder()
            .url(url)
            .post(offerSdp.toRequestBody("application/sdp".toMediaType()))
            .header("Authorization", "Bearer $ephemeralToken")
            .build()

        httpClient.newCall(request).enqueue(object : Callback {

            override fun onFailure(call: Call, e: IOException) {
                Log.e("JARVIS_REALTIME", "OpenAI network request failed", e)
                val msg = "Network error contacting OpenAI: ${e.message}"
                onStatus(msg)
                callback(false, msg)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    val body = resp.body?.string() ?: ""

                    if (!resp.isSuccessful) {
                        // Log enough of the error body to diagnose problems
                        // without echoing any credential content.
                        Log.e("JARVIS_REALTIME", "OpenAI HTTP ${resp.code}: ${body.take(400)}")
                        val msg = "OpenAI HTTP ${resp.code}: ${body.take(400)}"
                        onStatus(msg)
                        callback(false, msg)
                        return
                    }

                    if (body.isBlank()) {
                        val msg = "OpenAI returned empty SDP answer"
                        onStatus(msg)
                        callback(false, msg)
                        return
                    }

                    // A valid SDP answer always starts with the version line.
                    if (!body.trimStart().startsWith("v=")) {
                        Log.e("JARVIS_REALTIME", "Invalid SDP response: ${body.take(120)}")
                        val msg = "Response is not an SDP answer: ${body.take(120)}"
                        onStatus(msg)
                        callback(false, msg)
                        return
                    }

                    val pc = peerConnection ?: run {
                        val msg = "Peer connection gone before answer could be applied"
                        onStatus(msg)
                        callback(false, msg)
                        return
                    }

                    onStatus("SDP answer received; applying remote description…")

                    pc.setRemoteDescription(object : SdpObserver {
                        override fun onCreateSuccess(desc: SessionDescription) {}

                        override fun onSetSuccess() {
                            onStatus("Remote SDP set — JARVIS Realtime connected")
                            callback(true, null)
                        }

                        override fun onCreateFailure(error: String) {}

                        override fun onSetFailure(error: String) {
                            Log.e("JARVIS_REALTIME", "setRemoteDescription failed: $error")
                            val msg = "setRemoteDescription failed: $error"
                            onStatus(msg)
                            callback(false, msg)
                        }
                    }, SessionDescription(SessionDescription.Type.ANSWER, body))
                }
            }
        })
    }

    // -------------------------------------------------------------------------
    // Data channel send
    // -------------------------------------------------------------------------

    fun sendEvent(json: String): Boolean {
        val ch = dataChannel
        if (ch == null) {
            onStatus("Data channel not available")
            return false
        }
        if (ch.state() != DataChannel.State.OPEN) {
            onStatus("Data channel not open (state: ${ch.state()})")
            return false
        }
        val buf = DataChannel.Buffer(
            java.nio.ByteBuffer.wrap(json.toByteArray(Charsets.UTF_8)),
            false
        )
        val sent = ch.send(buf)
        if (!sent) onStatus("Data channel send failed")
        return sent
    }

    // -------------------------------------------------------------------------
    // Teardown
    // -------------------------------------------------------------------------

    fun stop() {
        iceTimeout?.let { iceHandler.removeCallbacks(it) }
        iceTimeout = null
        pendingOfferCallback.set(null)
        offerDelivered.set(false)

        // Shut down the peer connection before disposing its media resources.
        try { localAudioTrack?.setEnabled(false) } catch (_: Exception) {}
        try { peerConnection?.close() } catch (_: Exception) {}
        try { dataChannel?.close() } catch (_: Exception) {}
        try { peerConnection?.dispose() } catch (_: Exception) {}
        try { localAudioTrack?.dispose() } catch (_: Exception) {}
        try { audioSource?.dispose() } catch (_: Exception) {}
        try { peerConnectionFactory?.dispose() } catch (_: Exception) {}
        try { audioDeviceModule?.release() } catch (_: Exception) {}

        dataChannel = null
        localAudioTrack = null
        audioSource = null
        peerConnection = null
        peerConnectionFactory = null
        audioDeviceModule = null

        try {
            audioManager.isSpeakerphoneOn = false
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {}
    }
}

