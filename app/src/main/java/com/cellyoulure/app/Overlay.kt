package com.cellyoulure.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The floating widget. A bubble you can drag anywhere; tap it to open the panel, long-press it to
 * hide everything (bring it back from the notification or the Quick Settings tile).
 */
@SuppressLint("ClickableViewAccessibility", "SetTextI18n")
class Overlay(private val svc: LinkService) {
    private val ctx: Context = svc
    private val wm = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = svc.prefs
    private val density = ctx.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop

    private var shown = false
    private var expanded = false
    private var sizeIdx = 1
    private val sizes = floatArrayOf(0.6f, 0.8f, 0.98f)

    private val bubble = TextView(ctx)
    private val bubbleLp = baseLp(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT).apply {
        x = dp(8); y = dp(160)
    }

    private var panel: LinearLayout? = null
    private var panelLp: WindowManager.LayoutParams? = null

    // Primary panel parts
    private var renderer: SurfaceViewRenderer? = null
    private var videoBox: FrameLayout? = null
    private var placeholder: TextView? = null
    private var attached: VideoTrack? = null
    private var frameW = 0
    private var frameH = 0
    private var keyboardRow: LinearLayout? = null
    private var input: EditText? = null
    private val refreshers = ArrayList<() -> Unit>()

    init {
        bubble.apply {
            text = "◎"
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            width = dp(54); height = dp(54)
            elevation = dp(6).toFloat()
        }
        bubble.setOnTouchListener(BubbleTouch())
        paintBubble()
    }

    private fun baseLp(w: Int, h: Int) = WindowManager.LayoutParams(
        w, h,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }

    // ------------------------------------------------------------------ show / hide

    fun show() {
        if (shown || !Settings.canDrawOverlays(ctx)) return
        runCatching { wm.addView(bubble, bubbleLp) }.onFailure { return }
        shown = true
        if (expanded) openPanel()
        refresh()
    }

    fun hide() {
        if (!shown) return
        closePanel()
        runCatching { wm.removeView(bubble) }
        shown = false
    }

    fun destroy() {
        hide()
        attached = null
    }

    /** Open the panel (used when a view is started from the app). */
    fun expand() {
        if (!shown) show()
        if (shown && !expanded) openPanel()
    }

    fun refresh() {
        paintBubble()
        refreshers.forEach { it() }
    }

    private fun paintBubble() {
        val color = if (svc.prefs.isPrimary) {
            when {
                svc.view?.connected == true -> 0xFF2FBF71.toInt()
                svc.isViewing() -> 0xFFE0A030.toInt()
                else -> 0xFF3A4150.toInt()
            }
        } else {
            when {
                svc.hostSession != null -> 0xFFE04848.toInt()
                svc.share != null -> 0xFF2FBF71.toInt()
                else -> 0xFF3A4150.toInt()
            }
        }
        bubble.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            setStroke(dp(2), 0x55FFFFFF)
        }
    }

    private inner class BubbleTouch : View.OnTouchListener {
        private var downX = 0f; private var downY = 0f
        private var startX = 0; private var startY = 0
        private var downAt = 0L
        private var dragging = false

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = bubbleLp.x; startY = bubbleLp.y
                    downAt = System.currentTimeMillis(); dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!dragging && hypot(dx, dy) > slop) dragging = true
                    if (dragging) {
                        bubbleLp.x = startX + dx.toInt(); bubbleLp.y = startY + dy.toInt()
                        runCatching { wm.updateViewLayout(bubble, bubbleLp) }
                    }
                }
                MotionEvent.ACTION_UP -> if (!dragging) {
                    if (System.currentTimeMillis() - downAt > 650) {
                        svc.setWidgetVisible(false)
                        Toast.makeText(ctx, "Widget hidden. Bring it back from the notification or the Quick Settings tile.", Toast.LENGTH_LONG).show()
                    } else {
                        if (expanded) closePanel() else openPanel()
                    }
                }
            }
            return true
        }
    }

    // ------------------------------------------------------------------ panel

    private fun screenW() = ScreenShare.realMetrics(ctx).widthPixels
    private fun screenH() = ScreenShare.realMetrics(ctx).heightPixels

    private fun openPanel() {
        closePanel()
        expanded = true
        refreshers.clear()
        val p = if (prefs.isPrimary) buildPrimaryPanel() else buildSecondaryPanel()
        val lp = baseLp(panelWidth(), WindowManager.LayoutParams.WRAP_CONTENT).apply {
            x = ((screenW() - panelWidth()) / 2).coerceAtLeast(0)
            y = (bubbleLp.y + dp(64)).coerceAtMost(screenH() / 3)
        }
        panel = p; panelLp = lp
        runCatching { wm.addView(p, lp) }
        refresh()
    }

    private fun closePanel() {
        val p = panel ?: run { expanded = false; return }
        renderer?.let { r ->
            attached?.let { t -> runCatching { t.removeSink(r) } }
            r.release()
        }
        renderer = null; videoBox = null; placeholder = null; keyboardRow = null; input = null
        runCatching { wm.removeView(p) }
        panel = null; panelLp = null
        refreshers.clear()
        expanded = false
    }

    private fun panelWidth() = (screenW() * sizes[sizeIdx]).toInt()

    private fun card(): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(10), dp(8), dp(10), dp(10))
        background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0xF2141A22.toInt()); setStroke(dp(1), 0x33FFFFFF) }
        elevation = dp(8).toFloat()
    }

    private fun label(text: String, size: Float = 13f, color: Int = 0xFFCDD5E0.toInt()) = TextView(ctx).apply {
        this.text = text; textSize = size; setTextColor(color)
    }

    private fun btn(text: String, onClick: () -> Unit) = TextView(ctx).apply {
        this.text = text
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setPadding(dp(10), dp(8), dp(10), dp(8))
        background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(0xFF2A313D.toInt()) }
        setOnClickListener { onClick() }
    }

    private fun tint(v: TextView, on: Boolean, onColor: Int = 0xFF2FBF71.toInt()) {
        (v.background as? GradientDrawable)?.setColor(if (on) onColor else 0xFF2A313D.toInt())
    }

    private fun row(vararg views: View, weight: Boolean = true) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEachIndexed { i, v ->
            val lp = if (weight) LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            else LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            if (i > 0) lp.leftMargin = dp(6)
            addView(v, lp)
        }
    }

    private fun spaced(v: View, top: Int = 8) = v.also {
        it.layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }
    }

    private fun header(p: LinearLayout, title: String): LinearLayout {
        val t = label(title, 14f, Color.WHITE).apply { setPadding(dp(4), 0, 0, 0) }
        val size = btn("⤢") { sizeIdx = (sizeIdx + 1) % sizes.size; panelLp?.let { it.width = panelWidth(); it.x = ((screenW() - it.width) / 2).coerceAtLeast(0); runCatching { wm.updateViewLayout(p, it) } }; resizeVideo() }
        val min = btn("–") { closePanel() }
        val hide = btn("✕") {
            svc.setWidgetVisible(false)
            Toast.makeText(ctx, "Widget hidden. Bring it back from the notification or the Quick Settings tile.", Toast.LENGTH_LONG).show()
        }
        val h = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(t, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (prefs.isPrimary) addView(size, LinearLayout.LayoutParams(dp(40), dp(34)).apply { leftMargin = dp(4) })
            addView(min, LinearLayout.LayoutParams(dp(40), dp(34)).apply { leftMargin = dp(4) })
            addView(hide, LinearLayout.LayoutParams(dp(40), dp(34)).apply { leftMargin = dp(4) })
        }
        // Drag the panel by its header.
        var dx = 0f; var dy = 0f; var sx = 0; var sy = 0
        h.setOnTouchListener { _, e ->
            val lp = panelLp ?: return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; sx = lp.x; sy = lp.y }
                MotionEvent.ACTION_MOVE -> { lp.x = sx + (e.rawX - dx).toInt(); lp.y = sy + (e.rawY - dy).toInt(); runCatching { wm.updateViewLayout(p, lp) } }
            }
            true
        }
        return h
    }

    // ---------------- Primary ----------------

    private fun buildPrimaryPanel(): LinearLayout {
        val p = card()
        p.addView(header(p, "Cell-You-Lure"))

        // Device picker
        val chips = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val scroller = HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false; addView(chips) }
        p.addView(spaced(scroller))
        refreshers.add {
            chips.removeAllViews()
            val peers = prefs.peers()
            if (peers.isEmpty()) chips.addView(label("No linked devices yet. Open the app to add one."))
            peers.forEachIndexed { i, peer ->
                val online = svc.signaling.isOnline(peer.id)
                val near = svc.signaling.isNearby(peer.id)
                val dot = if (online) "●" else "○"
                val c = btn("$dot ${peer.name}${if (near) " · Wi-Fi" else ""}") { svc.selectPeer(peer.id) }
                c.setTextColor(if (online) Color.WHITE else 0xFF8792A2.toInt())
                tint(c, peer.id == svc.selectedPeer, 0xFF2D5BD7.toInt())
                chips.addView(c, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { if (i > 0) leftMargin = dp(6) })
            }
        }

        // Video
        val box = FrameLayout(ctx).apply {
            background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(Color.BLACK) }
            clipToOutline = true
        }
        val r = SurfaceViewRenderer(ctx)
        r.init(Rtc.egl.eglBaseContext, object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() { box.post { placeholder?.visibility = View.GONE } }
            override fun onFrameResolutionChanged(w: Int, h: Int, rotation: Int) {
                box.post {
                    if (rotation % 180 == 0) { frameW = w; frameH = h } else { frameW = h; frameH = w }
                    resizeVideo()
                }
            }
        })
        r.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        r.setZOrderMediaOverlay(true)
        r.setEnableHardwareScaler(true)
        // WRAP_CONTENT + center: the renderer sizes itself to the video's aspect ratio (no cropping),
        // so touch positions can be mapped straight onto its bounds.
        box.addView(r, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        val ph = label("Pick a device and tap View", 13f, 0xFF8792A2.toInt()).apply { gravity = Gravity.CENTER }
        box.addView(ph, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        box.setOnTouchListener(VideoTouch(box))
        renderer = r; videoBox = box; placeholder = ph
        p.addView(box, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, videoHeight()).apply { topMargin = dp(8) })
        attached?.addSink(r)
        if (attached != null) ph.visibility = View.GONE

        // Status
        val status = label("", 12f, 0xFF9FB0C4.toInt())
        p.addView(spaced(status, 6))
        refreshers.add {
            val sel = svc.selectedPeer
            val st = sel?.let { svc.peerStatus[it] }
            val extra = when {
                sel == null -> ""
                st == null -> ""
                st.optBoolean("a11y") == false -> " (control not enabled on that phone)"
                st.optBoolean("control") == false -> " (control blocked on that phone)"
                else -> ""
            }
            status.text = (svc.viewState.ifEmpty { if (sel != null) "Ready" else "" }) + extra
            if (attached == null) placeholder?.apply {
                visibility = View.VISIBLE
                text = if (svc.isViewing()) "Waiting for video…" else "Pick a device and tap View"
            }
        }

        // Main toggles
        val viewBtn = btn("View") { if (svc.isViewing()) svc.stopView() else svc.startView() }
        val ctlBtn = btn("Control") { svc.controlOn = !svc.controlOn; refresh() }
        val kbBtn = btn("⌨ Type") { toggleKeyboard() }
        p.addView(spaced(row(viewBtn, ctlBtn, kbBtn)))
        refreshers.add {
            viewBtn.text = if (svc.isViewing()) "■ Stop" else "▶ View"
            tint(viewBtn, svc.isViewing())
            ctlBtn.text = if (svc.controlOn) "Control: on" else "Control: off"
            tint(ctlBtn, svc.controlOn, 0xFF2D5BD7.toInt())
        }

        // Navigation keys for the remote phone
        fun key(k: String) = JSONObject().put("t", "key").put("k", k)
        p.addView(spaced(row(
            btn("◀") { svc.sendControl(key("back")) },
            btn("●") { svc.sendControl(key("home")) },
            btn("▤") { svc.sendControl(key("recents")) },
            btn("⇩") { svc.sendControl(key("notifications")) },
            btn("⏻") { svc.sendControl(key("power")) },
        ), 6))

        // Text entry for the remote phone
        val et = EditText(ctx).apply {
            hint = "Type here, sends to the other phone"
            setHintTextColor(0xFF6B7686.toInt())
            setTextColor(Color.WHITE)
            textSize = 14f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, _, _ -> sendTyped(); true }
        }
        val kb = row(
            et,
            btn("Send") { sendTyped() },
            btn("⌫") { svc.sendControl(JSONObject().put("t", "backspace")) },
            btn("↵") { svc.sendControl(JSONObject().put("t", "enter")) },
            weight = false,
        ).apply {
            (et.layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f }
            visibility = View.GONE
        }
        keyboardRow = kb; input = et
        p.addView(spaced(kb, 6))
        return p
    }

    private fun sendTyped() {
        val et = input ?: return
        val s = et.text.toString()
        if (s.isNotEmpty()) svc.sendControl(JSONObject().put("t", "text").put("s", s))
        et.setText("")
    }

    private fun toggleKeyboard() {
        val kb = keyboardRow ?: return
        val lp = panelLp ?: return
        val p = panel ?: return
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (kb.visibility == View.GONE) {
            kb.visibility = View.VISIBLE
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            runCatching { wm.updateViewLayout(p, lp) }
            input?.requestFocus()
            input?.postDelayed({ imm.showSoftInput(input, 0) }, 150)
        } else {
            imm.hideSoftInputFromWindow(input?.windowToken, 0)
            kb.visibility = View.GONE
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            runCatching { wm.updateViewLayout(p, lp) }
        }
    }

    private fun videoHeight(): Int {
        val w = panelWidth() - dp(20)
        val ratio = if (frameW > 0 && frameH > 0) frameH.toFloat() / frameW else 16f / 9f
        return (w * ratio).toInt().coerceAtMost((screenH() * 0.62f).toInt()).coerceAtLeast(dp(120))
    }

    private fun resizeVideo() {
        val box = videoBox ?: return
        val lp = box.layoutParams ?: return
        lp.height = videoHeight()
        box.layoutParams = lp
    }

    fun attachVideo(track: VideoTrack) {
        attached?.let { old -> renderer?.let { runCatching { old.removeSink(it) } } }
        attached = track
        renderer?.let { track.addSink(it) }
        refresh()
    }

    fun detachVideo() {
        attached?.let { t -> renderer?.let { runCatching { t.removeSink(it) } } }
        attached = null
        renderer?.clearImage()
        frameW = 0; frameH = 0
        resizeVideo()
        refresh()
    }

    /** Turns finger movement on the video into taps, long-presses and swipes on the remote phone. */
    private inner class VideoTouch(private val box: View) : View.OnTouchListener {
        private val pts = ArrayList<FloatArray>()
        private var downAt = 0L
        private var active = false

        private fun norm(x: Float, y: Float): FloatArray? {
            val r = renderer ?: return null
            if (frameW <= 0 || frameH <= 0 || r.width == 0 || r.height == 0) return null
            val nx = (x - r.left) / r.width; val ny = (y - r.top) / r.height
            if (nx < -0.02f || nx > 1.02f || ny < -0.02f || ny > 1.02f) return null
            return floatArrayOf(nx.coerceIn(0f, 1f), ny.coerceIn(0f, 1f))
        }

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            if (attached == null) return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pts.clear(); active = false
                    norm(e.x, e.y)?.let { pts.add(it); active = true; downAt = System.currentTimeMillis() }
                }
                MotionEvent.ACTION_MOVE -> if (active) norm(e.x, e.y)?.let { p ->
                    val last = pts.last()
                    if (abs(p[0] - last[0]) + abs(p[1] - last[1]) > 0.004f) pts.add(p)
                }
                MotionEvent.ACTION_UP -> if (active) {
                    active = false
                    norm(e.x, e.y)?.let { pts.add(it) }
                    val ms = System.currentTimeMillis() - downAt
                    val a = pts.first(); val b = pts.last()
                    val moved = pts.maxOf { hypot(it[0] - a[0], it[1] - a[1]) }
                    val msg = when {
                        moved < 0.015f && ms < 450 -> JSONObject().put("t", "tap").put("x", a[0]).put("y", a[1])
                        moved < 0.015f -> JSONObject().put("t", "long").put("x", a[0]).put("y", a[1]).put("ms", ms)
                        else -> {
                            val step = maxOf(1, pts.size / 30)
                            val arr = JSONArray()
                            pts.filterIndexed { i, _ -> i % step == 0 || i == pts.size - 1 }
                                .forEach { arr.put(JSONArray().put(it[0].toDouble()).put(it[1].toDouble())) }
                            JSONObject().put("t", "swipe").put("pts", arr).put("ms", ms.coerceIn(80, 3000))
                        }
                    }
                    if (b.isNotEmpty()) svc.sendControl(msg)
                }
                MotionEvent.ACTION_CANCEL -> active = false
            }
            return true
        }
    }

    // ---------------- Secondary ----------------

    private fun buildSecondaryPanel(): LinearLayout {
        val p = card()
        p.addView(header(p, "Cell-You-Lure"))
        val who = label("", 14f, Color.WHITE)
        val state = label("", 12f, 0xFF9FB0C4.toInt())
        p.addView(spaced(who, 6)); p.addView(spaced(state, 2))

        val shareBtn = btn("Sharing") {
            if (svc.share != null) svc.shareOff() else svc.requestConsent(userInitiated = true)
        }
        val ctlBtn = btn("Control") {
            prefs.allowControl = !prefs.allowControl
            svc.sendStatus("status")
            refresh()
        }
        p.addView(spaced(row(shareBtn, ctlBtn)))

        val disconnect = btn("Disconnect viewer") { svc.disconnectViewer() }
        p.addView(spaced(disconnect, 6))

        val a11y = btn("Enable remote control (Accessibility)…") {
            ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        p.addView(spaced(a11y, 6))

        p.addView(spaced(btn("Open app") {
            ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            closePanel()
        }, 6))

        refreshers.add {
            val primary = prefs.peers().firstOrNull()
            who.text = primary?.let { "Linked to ${it.name}" } ?: "Not linked. Open the app and enter a code."
            val online = primary != null && svc.signaling.isOnline(primary.id)
            state.text = when {
                primary == null -> ""
                svc.hostSession != null -> "Your screen is being viewed by ${primary.name}"
                svc.share != null -> "Sharing is on. ${primary.name} can view without asking again."
                else -> "Sharing is off. ${primary.name} will have to ask, and someone must tap \"Start now\" here." +
                    if (online) "" else "\n${primary.name} is not reachable right now."
            }
            shareBtn.text = if (svc.share != null) "Sharing: ON" else "Sharing: OFF"
            tint(shareBtn, svc.share != null)
            val a11yOn = ControlService.isEnabled(ctx)
            ctlBtn.text = if (prefs.allowControl) "Control: allowed" else "Control: blocked"
            tint(ctlBtn, prefs.allowControl && a11yOn, 0xFF2D5BD7.toInt())
            disconnect.visibility = if (svc.hostSession != null) View.VISIBLE else View.GONE
            a11y.visibility = if (a11yOn) View.GONE else View.VISIBLE
        }
        return p
    }
}
