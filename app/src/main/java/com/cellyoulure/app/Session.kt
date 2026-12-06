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
import java.util.concurrent.Executors

/**
 * One live view between the Primary and a Secondary. The Secondary is the offerer: it adds its
 * screen track and a "ctl" data channel; the Primary answers, shows the video, and sends control
 * events over the data channel. WebRTC picks the best route by itself: same Wi-Fi, Tailscale,
 * direct over the internet, or through a TURN relay if one is configured.
 *
 * All callbacks to [Callbacks] are delivered on the main thread, except sendSignal (any thread).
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
    /**
     * Every call into the PeerConnection runs on this one thread, and WebRTC's own callbacks only
     * queue work here. Nothing ever waits on a lock while WebRTC's signaling thread waits on us,
     * so the app can't freeze, and dispose() can't overlap another call.
     */
    private val rtc = Executors.newSingleThreadExecutor()
    private val pc: PeerConnection
    private val iceJsonInit = iceJson
    @Volatile private var dc: DataChannel? = null
    private var sender: RtpSender? = null
    private var bitrate = 0
    private var maxFps = 15
    private val queuedIce = ArrayList<IceCandidate>() // rtc thread only
    private var remoteSet = false                    // rtc thread only
    @Volatile var closed = false
        private set
    @Volatile var connected = false
        private set

    /** Run [f] on the rtc thread if the session is still open. */
    private fun onRtc(f: () -> Unit) {
        if (closed) return
        runCatching { rtc.execute { if (!closed) runCatching(f).onFailure { Log.w(tag, "rtc call failed", it) } } }
    }

    // ---- Secondary (offerer) side ----

    fun addVideo(track: VideoTrack, maxBitrate: Int, fps: Int) = onRtc {
        bitrate = maxBitrate
        maxFps = fps
        sender = pc.addTrack(track, listOf("cly"))
    }

    fun startOffer() = onRtc {
        dc = pc.createDataChannel("ctl", DataChannel.Init().apply { ordered = true }).also { register(it) }
        pc.createOffer(sdp { offer ->
            onRtc {
                pc.setLocalDescription(sdp {
                    onRtc {
                        applyBitrate()
                        cb.sendSignal(peerId, JSONObject().put("t", "offer").put("sid", sid).put("sdp", offer.description))
                    }
                }, offer)
            }
        }, MediaConstraints())
    }

    fun onAnswer(sdp: String) = onRtc {
        pc.setRemoteDescription(sdp { onRtc { remoteSet = true; flushIce() } },
            SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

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

    fun onOffer(sdp: String) = onRtc {
        pc.setRemoteDescription(sdp {
            onRtc {
                remoteSet = true
                flushIce()
                pc.createAnswer(sdp { answer ->
                    onRtc {
                        pc.setLocalDescription(sdp {
                            onRtc { cb.sendSignal(peerId, JSONObject().put("t", "answer").put("sid", sid).put("sdp", answer.description)) }
                        }, answer)
                    }
                }, MediaConstraints())
            }
        }, SessionDescription(SessionDescription.Type.OFFER, sdp))
    }

    // ---- both ----

    fun onRemoteIce(c: JSONObject) {
        val cand = IceCandidate(c.optString("mid"), c.optInt("idx"), c.optString("sdp"))
        onRtc { if (remoteSet) pc.addIceCandidate(cand) else queuedIce.add(cand) }
    }

    private fun flushIce() {
        queuedIce.forEach { pc.addIceCandidate(it) }
        queuedIce.clear()
    }

    fun sendControl(msg: JSONObject): Boolean {
        if (closed || dc == null) return false
        val bytes = msg.toString().toByteArray()
        onRtc {
            val ch = dc ?: return@onRtc
            if (ch.state() == DataChannel.State.OPEN) ch.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
        }
        return true
    }

    /** Call on the main thread. */
    fun close() {
        if (closed) return
        closed = true
        main.removeCallbacksAndMessages(null)
        // Let listeners detach from the remote track first; it is disposed with the connection below.
        cb.onClosed(this)
        runCatching {
            rtc.execute {
                runCatching { dc?.unregisterObserver(); dc?.close(); dc?.dispose() }
                runCatching { pc.close() }
                runCatching { pc.dispose() }
            }
            rtc.shutdown()
        }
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
            onRtc { dc = ch; register(ch) }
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
