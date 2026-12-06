package com.cellyoulure.app

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.view.Surface
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

/**
 * Screen capturer built on one VirtualDisplay that is resized (never recreated) when the phone
 * rotates. Android 14+ allows only one createVirtualDisplay per screen-capture permission, so this
 * is what lets a share survive rotation and pausing without asking the user again.
 */
class ProjectionCapturer(
    private val projection: MediaProjection,
    private val dpi: Int,
) : VideoCapturer, VideoSink {
    private var helper: SurfaceTextureHelper? = null
    private var observer: CapturerObserver? = null
    private var display: VirtualDisplay? = null
    private var surface: Surface? = null
    @Volatile var width = 0; private set
    @Volatile var height = 0; private set

    override fun initialize(h: SurfaceTextureHelper, ctx: Context, obs: CapturerObserver) {
        helper = h
        observer = obs
    }

    override fun startCapture(w: Int, h: Int, fps: Int) {
        val hlp = helper ?: return
        width = w; height = h
        hlp.handler.post {
            hlp.setTextureSize(w, h)
            val s = Surface(hlp.surfaceTexture)
            surface = s
            display = projection.createVirtualDisplay(
                "cly-screen", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, s, null, null
            )
            observer?.onCapturerStarted(true)
            hlp.startListening(this)
        }
    }

    override fun onFrame(frame: VideoFrame) {
        observer?.onFrameCaptured(frame)
    }

    /** Rotation or quality change: resize the same virtual display. */
    fun resize(w: Int, h: Int) {
        val hlp = helper ?: return
        if (w == width && h == height) return
        width = w; height = h
        hlp.handler.post {
            hlp.setTextureSize(w, h)
            display?.resize(w, h, dpi)
        }
    }

    /** Stop producing frames (nobody watching) without giving up the capture permission. */
    fun pause() { helper?.handler?.post { display?.surface = null } }
    fun resume() { helper?.handler?.post { display?.surface = surface; helper?.forceFrame() } }

    override fun changeCaptureFormat(w: Int, h: Int, fps: Int) = resize(w, h)

    override fun stopCapture() {
        val hlp = helper ?: return
        hlp.handler.post {
            hlp.stopListening()
            display?.release(); display = null
            surface?.release(); surface = null
            observer?.onCapturerStopped()
        }
    }

    override fun dispose() {}
    override fun isScreencast() = true
}
