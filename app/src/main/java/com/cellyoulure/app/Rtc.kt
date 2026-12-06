package com.cellyoulure.app

import android.content.Context
import org.json.JSONArray
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory

/** Process-wide WebRTC setup. */
object Rtc {
    lateinit var egl: EglBase
        private set
    lateinit var factory: PeerConnectionFactory
        private set

    @Synchronized
    fun init(ctx: Context) {
        if (::factory.isInitialized) return
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext).createInitializationOptions()
        )
        egl = EglBase.create()
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
    }

    fun iceServers(json: String): List<PeerConnection.IceServer> {
        val out = ArrayList<PeerConnection.IceServer>()
        val arr = runCatching { JSONArray(json) }.getOrElse { JSONArray() }
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val urls = o.optJSONArray("urls") ?: continue
            val list = (0 until urls.length()).map { urls.getString(it) }
            if (list.isEmpty()) continue
            val b = PeerConnection.IceServer.builder(list)
            o.optString("username").takeIf { it.isNotEmpty() }?.let { b.setUsername(it) }
            o.optString("credential").takeIf { it.isNotEmpty() }?.let { b.setPassword(it) }
            out.add(b.createIceServer())
        }
        if (out.isEmpty()) out.add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        return out
    }
}

/** Resolution / frame rate / bitrate for each quality level. */
data class Quality(val longSide: Int, val fps: Int, val bitrate: Int) {
    companion object {
        fun of(name: String) = when (name) {
            "low" -> Quality(800, 10, 500_000)
            "high" -> Quality(1600, 30, 3_000_000)
            else -> Quality(1280, 15, 1_500_000)
        }
    }
}
