package com.cellyoulure.app

import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import java.nio.ByteBuffer

/**
 * One live view between the Primary and a Secondary. The Secondary is the offerer: it adds its
 * screen track and a "ctl" data channel; the Primary answers, shows the video, and sends control
 * events over the data channel. WebRTC picks the best route by itself: same Wi-Fi, Tailscale,
 * direct over the internet, or through a TURN relay if one is configured.
 *
 * All callbacks are delivered on the main thread.
 */
class Session(
    val sid: String,
    val peerId: String,
    iceJson: String,
    private val cb: Callbacks,
) {
    interface Callbacks {
        fun sendSignal(peerId: String, msg: JSONObject)
        fun onRemoteVideo(s: Session, track: VideoTrack) {}
        fun onControl(s: Session, msg: JSONObject) {}
        fun onConnected(s: Session, connected: Boolean) {}
        fun onClosed(s: Session) {}
    }

    private val tag = "CLY-Session"
    private val main = Handler(Looper.getMainLooper())
    private val pc: PeerConnection
    private val iceJsonInit = iceJson
    private var dc: DataChannel? = null
    private var sender: RtpSender? = null
    private var bitrate = 0
    private val queuedIce = ArrayList<IceCandidate>()
    private var remoteSet = false
    @Volatile var closed = false
        private set
    @Volatile var connected = false
        private set

    // ---- Secondary (offerer) side ----

    private var maxFps = 15

    fun addVideo(track: VideoTrack, maxBitrate: Int, fps: Int) {
        bitrate = maxBitrate
        maxFps = fps
        sender = pc.addTrack(track, listOf("cly"))
    }

    fun startOffer() {
        dc = pc.createDataChannel("ctl", DataChannel.Init().apply { ordered = true }).also { register(it) }
        withPc { it.createOffer(sdp { offer ->
            withPc { p ->
                p.setLocalDescription(sdp {
                    withPc { applyBitrate() }
                    if (!closed) cb.sendSignal(peerId, JSONObject().put("t", "offer").put("sid", sid).put("sdp", offer.description))
                }, offer)
            }
        }, MediaConstraints()) }
    }

    fun onAnswer(sdp: String) {
        withPc { it.setRemoteDescription(sdp { main.post { remoteSet = true; flushIce() } },
            SessionDescription(SessionDescription.Type.ANSWER, sdp)) }
    }

    /** Runs [f] only while the connection is alive; never concurrently with dispose(). */
    private fun withPc(f: (PeerConnection) -> Unit) = synchronized(lock) { if (!closed) f(pc) }
    private val lock = Any()

    private fun applyBitrate() {
        val s = sender ?: return
        runCatching {
            val p = s.parameters
            p.encodings.forEach { it.maxBitrateBps = bitrate; it.maxFramerate = maxFps }
            // Screens are mostly text: keep it sharp and drop frames rather than resolution.
            p.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            s.parameters = p
        }.onFailure { Log.w(tag, "bitrate not applied", it) }
    }

    // ---- Primary (answerer) side ----

    fun onOffer(sdp: String) {
        withPc { it.setRemoteDescription(sdp {
            main.post { remoteSet = true; flushIce() }
            withPc { p ->
                p.createAnswer(sdp { answer ->
                    withPc { p2 ->
                        p2.setLocalDescription(sdp {
                            if (!closed) cb.sendSignal(peerId, JSONObject().put("t", "answer").put("sid", sid).put("sdp", answer.description))
                        }, answer)
                    }
                }, MediaConstraints())
            }
        }, SessionDescription(SessionDescription.Type.OFFER, sdp)) }
    }

    // ---- both ----

    fun onRemoteIce(c: JSONObject) {
        val cand = IceCandidate(c.optString("mid"), c.optInt("idx"), c.optString("sdp"))
        if (remoteSet) withPc { it.addIceCandidate(cand) } else queuedIce.add(cand)
    }

    private fun flushIce() {
        if (closed) return
        withPc { p -> queuedIce.forEach { p.addIceCandidate(it) } }
        queuedIce.clear()
    }

    fun sendControl(msg: JSONObject): Boolean {
        val ch = dc ?: return false
        if (ch.state() != DataChannel.State.OPEN) return false
        return ch.send(DataChannel.Buffer(ByteBuffer.wrap(msg.toString().toByteArray()), false))
    }

    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        main.removeCallbacksAndMessages(null)
        runCatching { dc?.unregisterObserver(); dc?.close(); dc?.dispose() }
        runCatching { pc.close() }
        // Let listeners detach from the remote track before it is disposed with the connection.
        cb.onClosed(this)
        synchronized(lock) { runCatching { pc.dispose() } }
    }

    /** Give up if the connection never comes up (lost offer/answer, unreachable network). */
    fun startWatchdog(ms: Long = 45_000) {
        main.postDelayed({ if (!closed && !connected) close() }, ms)
    }

    private fun register(ch: DataChannel) {
        ch.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer) {
                val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                val msg = runCatching { JSONObject(String(bytes)) }.getOrNull() ?: return
                main.post { if (!closed) cb.onControl(this@Session, msg) }
            }
        })
    }

    private val observer = object : PeerConnection.Observer {
        override fun onIceCandidate(c: IceCandidate) {
            main.post {
                if (closed) return@post
                cb.sendSignal(peerId, JSONObject().put("t", "ice").put("sid", sid)
                    .put("c", JSONObject().put("mid", c.sdpMid).put("idx", c.sdpMLineIndex).put("sdp", c.sdp)))
            }
        }

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            main.post {
                if (closed) return@post
                when (newState) {
                    PeerConnection.PeerConnectionState.CONNECTED -> { connected = true; cb.onConnected(this@Session, true) }
                    PeerConnection.PeerConnectionState.DISCONNECTED -> { connected = false; cb.onConnected(this@Session, false) }
                    PeerConnection.PeerConnectionState.FAILED,
                    PeerConnection.PeerConnectionState.CLOSED -> close()
                    else -> {}
                }
            }
        }

        override fun onTrack(transceiver: RtpTransceiver) {
            val track = transceiver.receiver.track() as? VideoTrack ?: return
            main.post { if (!closed) cb.onRemoteVideo(this@Session, track) }
        }

        override fun onDataChannel(ch: DataChannel) {
            main.post { if (!closed) { dc = ch; register(ch) } }
        }

        override fun onSignalingChange(s: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
        override fun onAddStream(s: MediaStream) {}
        override fun onRemoveStream(s: MediaStream) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(r: RtpReceiver, s: Array<out MediaStream>) {}
    }

    private fun sdp(onOk: (SessionDescription) -> Unit) = object : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) = onOk(d)
        override fun onSetSuccess() = onOk(SessionDescription(SessionDescription.Type.OFFER, ""))
        override fun onCreateFailure(e: String?) { Log.w(tag, "sdp create failed: $e"); main.post { close() } }
        override fun onSetFailure(e: String?) { Log.w(tag, "sdp set failed: $e"); main.post { close() } }
    }

    init {
        val cfg = PeerConnection.RTCConfiguration(Rtc.iceServers(iceJsonInit)).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        }
        pc = Rtc.factory.createPeerConnection(cfg, observer) ?: error("Could not create PeerConnection")
    }

}
