package com.cellyoulure.app

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Display
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/** Secondary's screen as a WebRTC video track. Lives from "share on" until "share off". */
class ScreenShare(
    private val ctx: Context,
    resultCode: Int,
    data: Intent,
    private var quality: Quality,
    private val onStopped: (ScreenShare) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val projection: MediaProjection =
        (ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager)
            .getMediaProjection(resultCode, data) ?: error("Screen capture permission was not granted")
    private val helper = SurfaceTextureHelper.create("cly-capture", Rtc.egl.eglBaseContext)
    private val source: VideoSource = Rtc.factory.createVideoSource(true)
    private val capturer: ProjectionCapturer
    val track: VideoTrack
    private var stopped = false
    private var paused = false

    private val projectionCallback = object : MediaProjection.Callback() {
        // The user stopped sharing from the system (cast icon / notification), or another app took over.
        override fun onStop() { main.post { stop() } }
    }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) {
            if (id != Display.DEFAULT_DISPLAY || stopped) return
            val (w, h) = targetSize()
            capturer.resize(w, h)
        }
    }

    init {
        // Android 14+ requires the callback before the virtual display is created.
        projection.registerCallback(projectionCallback, main)
        val metrics = realMetrics(ctx)
        capturer = ProjectionCapturer(projection, metrics.densityDpi)
        capturer.initialize(helper, ctx, source.capturerObserver)
        val (w, h) = targetSize()
        capturer.startCapture(w, h, quality.fps)
        source.adaptOutputFormat(quality.longSide, quality.longSide, quality.fps)
        track = Rtc.factory.createVideoTrack("screen", source)
        dm.registerDisplayListener(displayListener, main)
        pause()
    }

    /** Real screen size scaled so the long side fits the quality level; even numbers for the encoder. */
    private fun targetSize(): Pair<Int, Int> {
        val m = realMetrics(ctx)
        val scale = minOf(1f, quality.longSide.toFloat() / maxOf(m.widthPixels, m.heightPixels))
        fun even(v: Float) = (v.toInt() / 2) * 2
        return even(m.widthPixels * scale) to even(m.heightPixels * scale)
    }

    fun setQuality(q: Quality) {
        quality = q
        val (w, h) = targetSize()
        capturer.resize(w, h)
        source.adaptOutputFormat(q.longSide, q.longSide, q.fps)
    }

    fun pause() { if (!paused) { paused = true; capturer.pause() } }
    fun resume() { if (paused) { paused = false; capturer.resume() } }

    fun stop() {
        if (stopped) return
        stopped = true
        dm.unregisterDisplayListener(displayListener)
        runCatching { capturer.stopCapture() }
        // Give the capture thread a moment to release the display before tearing down.
        main.postDelayed({
            runCatching { track.dispose() }
            runCatching { source.dispose() }
            runCatching { helper.dispose() }
            runCatching { projection.unregisterCallback(projectionCallback); projection.stop() }
        }, 300)
        onStopped(this)
    }

    companion object {
        @Suppress("DEPRECATION")
        fun realMetrics(ctx: Context): DisplayMetrics {
            val d = (ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY)
            return DisplayMetrics().also { d.getRealMetrics(it) }
        }
    }
}
