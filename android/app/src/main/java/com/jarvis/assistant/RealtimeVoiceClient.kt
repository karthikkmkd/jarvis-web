package com.jarvis.assistant

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule

/**
 * Manages the full OpenAI Realtime WebRTC session lifecycle.
 *
 * Flow:
 *  1. fetchRealtimeToken()  — exchanges Cognito access token for an OpenAI
 *                             ephemeral key via the JARVIS backend.
 *  2. initialize()          — sets up PeerConnectionFactory with hardware AEC/NS
 *                             and switches AudioManager to MODE_IN_COMMUNICATION.
 *  3. createPeerConnection() — builds the RTCPeerConnection with STUN and the
 *                              "oai-events" data channel.
 *  4. createOffer()         — generates a local SDP offer, sets it as the local
 *                             description, then waits for ICE gathering to finish
 *                             (or fires after a 10-second best-effort timeout).
 *  5. connectToOpenAI()     — POSTs the finished offer SDP to
 *                             POST /v1/realtime/calls with
 *                             Content-Type: application/sdp and the ephemeral
 *                             key as the Bearer token.  Applies the returned
 *                             SDP answer as the remote description.
 *
 * Token note: the JARVIS backend at /prod/realtime-token calls
 * POST /v1/realtime/client_secrets and passes the response body through
 * unchanged (return result).  The OpenAI client_secrets response has the
 * ephemeral key at top-level "value" — confirmed by the official guide example:
 *   const EPHEMERAL_KEY = data.value;
 * Parsing is preserved from the original; a nested fallback is added for
 * schema resilience.
 *
 * Audio routing: onAddTrack() receives the remote audio track.  The WebRTC
 * Android engine renders it automatically via the JavaAudioDeviceModule once
 * MODE_IN_COMMUNICATION is active.  Speakerphone is turned on so the user
 * hears JARVIS without an earpiece.
 */
class RealtimeVoiceClient(
    context: Context,
    private val onStatus: (String) -> Unit,
    private val onEvent: (String) -> Unit
) {
    private val appContext  = context.applicationContext
    private val httpClient  = OkHttpClient()
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    companion object {
        private const val REALTIME_TOKEN_URL =
            "https://4rnk558awb.execute-api.ap-southeast-2.amazonaws.com/prod/realtime-token"

        // OpenAI Realtime WebRTC signalling endpoint (ephemeral-token path).
        // Accepts: Content-Type: application/sdp  (raw SDP text body).
        // Returns: raw SDP answer  (application/sdp, 200 OK).
        private const val OPENAI_CALLS_URL = "https://api.openai.com/v1/realtime/calls"

        // How long to wait for ICE gathering before sending the offer with
        // whatever candidates have been collected so far.  OpenAI's
        // /v1/realtime/calls endpoint does not support Trickle ICE; the
        // entire offer (including all gathered candidates) must be in one
        // HTTP request.  10 s matches the official browser reference code.
        private const val ICE_GATHER_TIMEOUT_MS = 10_000L
    }

    // -------------------------------------------------------------------------
    // 1. Token fetch
    // -------------------------------------------------------------------------

    fun fetchRealtimeToken(cognitoAccessToken: String, callback: (String?) -> Unit) {
        val request = Request.Builder()
            .url(REALTIME_TOKEN_URL)
            .post(RequestBody.create(null, ByteArray(0)))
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
    // WebRTC state
    // -------------------------------------------------------------------------

    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var dataChannel: DataChannel? = null
    private var audioDeviceModule: org.webrtc.audio.AudioDeviceModule? = null

    private var pendingOfferCallback: ((String?) -> Unit)? = null
    private var localDescriptionReady = false
    private var gatheredCandidateCount = 0
    private val iceHandler = Handler(Looper.getMainLooper())
    private var iceTimeout: Runnable? = null

    // -------------------------------------------------------------------------
    // ICE gather completion (called from both paths)
    // -------------------------------------------------------------------------

    private fun finishOffer(pc: PeerConnection?) {
        iceTimeout?.let { iceHandler.removeCallbacks(it) }
        iceTimeout = null
        val callback = pendingOfferCallback ?: return
        pendingOfferCallback = null
        val sdp = pc?.localDescription?.description
        if (sdp.isNullOrBlank()) {
            onStatus("Local SDP is empty after ICE gathering")
            callback(null)
        } else {
            onStatus("ICE gathering done ($gatheredCandidateCount candidates); preparing offer")
            callback(sdp)
        }
    }

    // -------------------------------------------------------------------------
    // 2. Initialize — factory + audio
    // -------------------------------------------------------------------------

    fun initialize() {
        // VoIP audio mode: activates the hardware AEC/NS pipeline and routes
        // audio correctly for a speaker-based voice call.
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        audioManager.isSpeakerphoneOn = true

        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions
                .builder(appContext)
                .createInitializationOptions()
        )

        // JavaAudioDeviceModule with hardware AEC/NS so the microphone path
        // through WebRTC correctly cancels echo from the loudspeaker.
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
                    .createIceServer()
            )
        ).apply {
            sdpSemantics             = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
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
                // Deliver the offer as soon as gathering is confirmed complete.
                if (state == PeerConnection.IceGatheringState.COMPLETE
                    && localDescriptionReady) {
                    finishOffer(peerConnection)
                }
            }

            override fun onIceCandidate(candidate: IceCandidate) {
                gatheredCandidateCount++
                onEvent("ICE candidate #$gatheredCandidateCount (${candidate.sdpMid})")
            }

            override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
            override fun onAddStream(stream: MediaStream) {}
            override fun onRemoveStream(stream: MediaStream) {}

            // OpenAI may open a data channel from the remote side.
            override fun onDataChannel(channel: DataChannel) {
                dataChannel = channel
                channel.registerObserver(makeDataChannelObserver(channel))
                onEvent("Remote data channel accepted: ${channel.label()}")
            }

            override fun onRenegotiationNeeded() {}

            /**
             * Remote audio routing fix.
             *
             * This callback fires once the peer connection processes the remote
             * SDP answer and receives an incoming audio track from OpenAI.
             *
             * With the WebRTC Android library and JavaAudioDeviceModule the
             * engine automatically renders incoming audio through the
             * AudioDeviceModule (and therefore to the Android AudioManager
             * output) once:
             *   (a) MODE_IN_COMMUNICATION is set (done in initialize()), and
             *   (b) the remote track is enabled.
             *
             * So we just enable the track here; no additional wiring is needed.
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

        // Outgoing microphone track.
        localAudioTrack?.let { track ->
            peerConnection?.addTrack(track, listOf("jarvis-audio"))
        }

        // "oai-events" data channel for JSON messages to/from OpenAI.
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

        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        }

        pc.createOffer(object : SdpObserver {

            override fun onCreateSuccess(offer: SessionDescription) {
                pendingOfferCallback  = callback
                localDescriptionReady = false
                gatheredCandidateCount = 0

                pc.setLocalDescription(object : SdpObserver {
                    override fun onCreateSuccess(desc: SessionDescription) {}

                    override fun onSetSuccess() {
                        localDescriptionReady = true
                        onEvent("Local description set; waiting for ICE candidates")

                        if (pc.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) {
                            // Already complete (loopback / emulator).
                            finishOffer(pc)
                        } else {
                            // Arm the best-effort timeout.  When it fires we
                            // send whatever candidates exist rather than
                            // failing entirely — host candidates often suffice.
                            iceTimeout?.let { iceHandler.removeCallbacks(it) }
                            val t = Runnable {
                                if (pendingOfferCallback != null) {
                                    onStatus(
                                        "ICE gather timeout (${ICE_GATHER_TIMEOUT_MS / 1000}s): " +
                                        "$gatheredCandidateCount candidates gathered, " +
                                        "state=${pc.iceGatheringState()} — sending best-effort offer"
                                    )
                                    finishOffer(pc)
                                }
                            }
                            iceTimeout = t
                            iceHandler.postDelayed(t, ICE_GATHER_TIMEOUT_MS)
                        }
                    }

                    override fun onCreateFailure(error: String) {
                        pendingOfferCallback = null
                        iceTimeout?.let { iceHandler.removeCallbacks(it) }
                        onStatus("setLocalDescription failed: $error")
                        callback(null)
                    }

                    override fun onSetFailure(error: String) {
                        pendingOfferCallback = null
                        iceTimeout?.let { iceHandler.removeCallbacks(it) }
                        onStatus("setLocalDescription failed: $error")
                        callback(null)
                    }
                }, offer)
            }

            override fun onSetSuccess() {}

            override fun onCreateFailure(error: String) {
                pendingOfferCallback = null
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
     * POSTs the gathered SDP offer to POST /v1/realtime/calls and applies the
     * SDP answer returned in the response body.
     *
     * Request:
     *   POST https://api.openai.com/v1/realtime/calls
     *   Authorization: Bearer <ephemeral_key>
     *   Content-Type: application/sdp
     *   Body: raw SDP offer text
     *
     * Response (success):
     *   200 OK / 201 Created
     *   Content-Type: application/sdp
     *   Body: raw SDP answer text  (starts with "v=0\r\n…")
     */
    fun connectToOpenAI(
        ephemeralToken: String,
        offerSdp: String,
        callback: (Boolean, String?) -> Unit
    ) {
        onStatus("Sending SDP offer to OpenAI…")

        val request = Request.Builder()
            .url(OPENAI_CALLS_URL)
            .post(offerSdp.toRequestBody("application/sdp".toMediaType()))
            .header("Authorization", "Bearer $ephemeralToken")
            .build()

        httpClient.newCall(request).enqueue(object : Callback {

            override fun onFailure(call: Call, e: IOException) {
                val msg = "Network error contacting OpenAI: ${e.message}"
                onStatus(msg)
                callback(false, msg)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    val body = resp.body?.string() ?: ""

                    if (!resp.isSuccessful) {
                        // Include enough of the error body to diagnose problems
                        // without risking echoing any credential content.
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
        iceTimeout          = null
        pendingOfferCallback = null

        try { dataChannel?.close()           } catch (_: Exception) {}
        try { localAudioTrack?.setEnabled(false) } catch (_: Exception) {}
        try { localAudioTrack?.dispose()     } catch (_: Exception) {}
        try { audioSource?.dispose()         } catch (_: Exception) {}
        try { peerConnection?.close()        } catch (_: Exception) {}
        try { peerConnection?.dispose()      } catch (_: Exception) {}
        try { peerConnectionFactory?.dispose() } catch (_: Exception) {}
        try { audioDeviceModule?.release()   } catch (_: Exception) {}

        dataChannel           = null
        localAudioTrack       = null
        audioSource           = null
        peerConnection        = null
        peerConnectionFactory = null
        audioDeviceModule     = null

        // Restore normal audio mode after the voice session ends.
        try {
            audioManager.isSpeakerphoneOn = false
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {}
    }
}
