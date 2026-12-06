package com.cellyoulure.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.json.JSONObject
import org.webrtc.VideoTrack
import java.util.UUID

/**
 * The always-on background part of the app (a foreground service, so Android keeps it alive and
 * shows a notification). It keeps the link to the other phones, runs the floating widget, and
 * owns the video sessions.
 *
 * Primary: picks a Secondary, asks it to share, shows the video, sends control.
 * Secondary: answers the Primary, shares its screen (with Android's permission), carries out control.
 */
class LinkService : Service() {

    companion object {
        const val ACTION_SHOW_WIDGET = "cly.SHOW_WIDGET"
        const val ACTION_HIDE_WIDGET = "cly.HIDE_WIDGET"
        const val ACTION_STOP = "cly.STOP"
        const val ACTION_RELOAD = "cly.RELOAD"
        const val ACTION_SHARE_ON = "cly.SHARE_ON"
        const val ACTION_SHARE_OFF = "cly.SHARE_OFF"
        const val ACTION_PROJECTION_OK = "cly.PROJECTION_OK"
        const val ACTION_PROJECTION_DENIED = "cly.PROJECTION_DENIED"

        private const val NOTIF_ID = 1
        private const val CONSENT_NOTIF_ID = 2
        private const val CH_LINK = "link"
        private const val CH_ALERT = "alert"

        fun start(ctx: Context) = command(ctx, null)

        fun command(ctx: Context, action: String?) {
            val i = Intent(ctx, LinkService::class.java).setAction(action)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) = ctx.stopService(Intent(ctx, LinkService::class.java))
    }

    private val tag = "CLY-Link"
    private val main = Handler(Looper.getMainLooper())
    lateinit var prefs: Prefs
        private set
    lateinit var signaling: Signaling
        private set
    private var overlay: Overlay? = null

    // ---------- Primary state ----------
    var selectedPeer: String? = null
        private set
    var view: Session? = null
        private set
    var viewState: String = ""
        private set
    var remoteTrack: VideoTrack? = null
        private set
    var controlOn = true
    private var pendingSid: String? = null
    private var offerReceived = false
    /** ICE candidates that arrived before the offer they belong to. */
    private val earlyIce = ArrayList<JSONObject>()
    /** Latest hello/status from each Secondary: share on?, control allowed?, accessibility on? */
    val peerStatus = HashMap<String, JSONObject>()

    // ---------- Secondary state ----------
    var share: ScreenShare? = null
        private set
    var hostSession: Session? = null
        private set
    private var pendingReq: JSONObject? = null
    var primaryAcked = false
        private set
    private var lastCtlWarning = 0L
    private var destroyed = false

    private val tick = object : Runnable {
        override fun run() {
            if (!prefs.isPrimary) sendStatus("status")
            main.postDelayed(this, 60_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        Hub.service = this
        Rtc.init(this)
        createChannels()
        goForeground()
        selectedPeer = prefs.peers().firstOrNull()?.id
        signaling = Signaling(this, prefs,
            onMessage = { from, msg -> main.post { onSignal(from, msg) } },
            onStateChanged = { main.post { stateChanged() } })
        signaling.onCloudConnected = { main.post { onCloudUp() } }
        signaling.start()
        overlay = Overlay(this)
        if (prefs.widgetVisible) overlay?.show()
        main.postDelayed(tick, 5_000)
        Hub.changed()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground() // every startForegroundService() must be followed by this
        when (intent?.action) {
            ACTION_SHOW_WIDGET -> setWidgetVisible(true)
            ACTION_HIDE_WIDGET -> setWidgetVisible(false)
            ACTION_STOP -> { prefs.serviceEnabled = false; stopSelf() }
            ACTION_RELOAD -> reload()
            ACTION_SHARE_ON -> requestConsent(userInitiated = true)
            ACTION_SHARE_OFF -> shareOff()
            ACTION_PROJECTION_OK -> {
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>("data")
                if (data != null) onProjectionOk(intent.getIntExtra("code", 0), data)
            }
            ACTION_PROJECTION_DENIED -> onProjectionDenied()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        main.removeCallbacksAndMessages(null)
        stopView()
        hostSession?.close()
        share?.stop()
        overlay?.destroy()
        overlay = null
        signaling.stop()
        Hub.service = null
        Hub.changed()
        super.onDestroy()
    }

    // ================= common =================

    fun stateChanged() {
        if (destroyed) return
        overlay?.refresh()
        updateNotification()
        Hub.changed()
    }

    /** Show the widget with its panel open (used by "View" in the app). */
    fun showPanel() {
        prefs.widgetVisible = true
        overlay?.expand()
        stateChanged()
    }

    fun setWidgetVisible(v: Boolean) {
        prefs.widgetVisible = v
        if (v) overlay?.show() else overlay?.hide()
        stateChanged()
    }

    /** Pairing changed (new link, unlink, settings): reconnect to the right channel. */
    fun reload() {
        if (prefs.peers().none { it.id == selectedPeer }) selectedPeer = prefs.peers().firstOrNull()?.id
        primaryAcked = false
        signaling.restartCloud()
        stateChanged()
    }

    private fun onCloudUp() {
        if (prefs.isPrimary) {
            prefs.peers().forEach { signaling.send(it.id, JSONObject().put("t", "hello_req")) }
        } else {
            sendStatus("hello")
        }
    }

    fun isOnCellular(): Boolean {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    fun peerName(id: String?) = prefs.peers().firstOrNull { it.id == id }?.name ?: "device"

    private fun onSignal(from: String, msg: JSONObject) {
        if (destroyed) return
        when (msg.optString("t")) {
            // ---- Secondary -> Primary ----
            "hello", "status" -> if (prefs.isPrimary) {
                val pk = msg.optString("_pendingKey").takeIf { it.isNotEmpty() }
                val name = msg.optString("name").ifEmpty { "Phone" }.take(40)
                val known = prefs.peer(from)
                when {
                    pk != null -> {
                        prefs.upsertPeer(Peer(from, name, pk))
                        prefs.removePendingKey(pk)
                        if (selectedPeer == null) selectedPeer = from
                        notifyOnce("Linked: $name", "$name can now be viewed from this phone.")
                    }
                    known == null -> return
                    known.name != name -> prefs.upsertPeer(known.copy(name = name))
                }
                peerStatus[from] = msg
                if (msg.optString("t") == "hello" || pk != null) {
                    signaling.send(from, JSONObject().put("t", "hello_ack").put("name", prefs.deviceName).put("ice", prefs.iceJson()))
                }
                stateChanged()
            }
            "consent_wait" -> if (msg.optString("sid") == pendingSid) {
                viewState = "Waiting on ${peerName(from)}: someone must tap \"Start now\" there"
                stateChanged()
            }
            "view_denied" -> if (msg.optString("sid") == pendingSid) {
                pendingSid = null
                viewState = msg.optString("reason", "Declined")
                stateChanged()
            }
            "offer" -> if (prefs.isPrimary && msg.optString("sid") == pendingSid && from == selectedPeer) {
                view?.close()
                val s = Session(msg.getString("sid"), from, prefs.iceJson(), sessionCallbacks)
                view = s
                offerReceived = true
                viewState = "Connecting…"
                s.onOffer(msg.getString("sdp"))
                earlyIce.forEach { s.onRemoteIce(it) }
                earlyIce.clear()
                s.startWatchdog()
                stateChanged()
            }

            // ---- Primary -> Secondary ----
            "hello_req" -> if (!prefs.isPrimary && isMyPrimary(from)) sendStatus("hello")
            "hello_ack" -> if (!prefs.isPrimary && isMyPrimary(from)) {
                msg.optString("ice").takeIf { it.startsWith("[") }?.let { prefs.receivedIce = it }
                val p = prefs.peer(from)!!
                val n = msg.optString("name").take(40)
                if (n.isNotEmpty() && n != p.name) prefs.upsertPeer(p.copy(name = n))
                primaryAcked = true
                stateChanged()
            }
            "view_req" -> if (!prefs.isPrimary && isMyPrimary(from)) handleViewRequest(msg)
            "answer" -> hostSession?.takeIf { it.sid == msg.optString("sid") }?.onAnswer(msg.getString("sdp"))
            "unpair" -> if (!prefs.isPrimary && isMyPrimary(from)) {
                hostSession?.close()
                share?.stop()
                prefs.removePeer(from)
                notifyOnce("Unlinked", "The Primary phone removed this device.")
                reload()
            }

            // ---- both ----
            "ice" -> {
                val sid = msg.optString("sid")
                val s = sessionFor(sid)
                if (s != null) s.onRemoteIce(msg.getJSONObject("c"))
                else if (prefs.isPrimary && sid == pendingSid && earlyIce.size < 50) earlyIce.add(msg.getJSONObject("c"))
            }
            "stop" -> {
                val sid = msg.optString("sid")
                sessionFor(sid)?.close()
                if (pendingReq?.optString("sid") == sid) pendingReq = null
            }
        }
    }

    private fun isMyPrimary(id: String) = prefs.peers().firstOrNull()?.id == id

    private fun sessionFor(sid: String): Session? =
        view?.takeIf { it.sid == sid } ?: hostSession?.takeIf { it.sid == sid }

    private val sessionCallbacks = object : Session.Callbacks {
        override fun sendSignal(peerId: String, msg: JSONObject) { signaling.send(peerId, msg) }

        override fun onRemoteVideo(s: Session, track: VideoTrack) {
            if (s != view) return
            remoteTrack = track
            overlay?.attachVideo(track)
            stateChanged()
        }

        override fun onControl(s: Session, msg: JSONObject) {
            if (s == hostSession) onControlFromPrimary(msg)
            else if (s == view) when (msg.optString("t")) {
                "ctl_off" -> { viewState = "Control is turned off on ${peerName(s.peerId)}"; stateChanged() }
                "ctl_unavail" -> { viewState = "Turn on Cell-You-Lure in Accessibility on ${peerName(s.peerId)} to control it"; stateChanged() }
            }
        }

        override fun onConnected(s: Session, connected: Boolean) {
            if (s == view) viewState = if (connected) "Connected" else "Connection interrupted, retrying…"
            stateChanged()
        }

        override fun onClosed(s: Session) {
            if (s == view) {
                view = null
                pendingSid = null
                earlyIce.clear()
                remoteTrack = null
                overlay?.detachVideo()
                if (viewState == "Connected" || viewState.startsWith("Connecting") || viewState.startsWith("Connection"))
                    viewState = "View ended"
            }
            if (s == hostSession) {
                hostSession = null
                share?.pause()
            }
            stateChanged()
        }
    }

    // ================= Primary =================

    fun selectPeer(id: String) {
        if (id == selectedPeer) return
        stopView()
        selectedPeer = id
        viewState = ""
        stateChanged()
    }

    fun effectiveQuality(): String = if (prefs.lowOnCellular && isOnCellular()) "low" else prefs.quality

    fun startView() {
        val peer = selectedPeer ?: run { viewState = "Link a device first"; stateChanged(); return }
        stopView()
        val sid = UUID.randomUUID().toString()
        pendingSid = sid
        offerReceived = false
        earlyIce.clear()
        val req = JSONObject().put("t", "view_req").put("sid", sid).put("q", effectiveQuality())
            .put("lc", prefs.lowOnCellular).put("ice", prefs.iceJson())
        val sent = signaling.send(peer, req)
        viewState = when {
            !sent -> "Can't reach ${peerName(peer)}: no internet connection and not on the same Wi-Fi"
            !signaling.isOnline(peer) -> "${peerName(peer)} looks offline. Trying anyway…"
            else -> "Asking ${peerName(peer)} to share…"
        }
        main.postDelayed({
            if (pendingSid == sid && !offerReceived) {
                pendingSid = null
                viewState = "No answer from ${peerName(peer)}. Is the app running there?"
                stateChanged()
            }
        }, 90_000)
        stateChanged()
    }

    fun stopView() {
        pendingSid = null
        earlyIce.clear()
        view?.let {
            signaling.send(it.peerId, JSONObject().put("t", "stop").put("sid", it.sid))
            it.close()
        }
        view = null
    }

    fun isViewing() = view != null || pendingSid != null

    fun sendControl(msg: JSONObject) {
        if (!controlOn) return
        view?.sendControl(msg)
    }

    fun unpair(id: String) {
        signaling.send(id, JSONObject().put("t", "unpair"))
        if (view?.peerId == id) stopView()
        prefs.removePeer(id)
        peerStatus.remove(id)
        reload()
    }

    // ================= Secondary =================

    fun sendStatus(type: String) {
        val primary = prefs.peers().firstOrNull() ?: return
        val a11y = ControlService.isEnabled(this)
        signaling.send(primary.id, JSONObject().put("t", type).put("name", prefs.deviceName)
            .put("share", share != null).put("control", prefs.allowControl && a11y).put("a11y", a11y))
    }

    private fun handleViewRequest(req: JSONObject) {
        val primary = prefs.peers().firstOrNull() ?: return
        var q = req.optString("q", "medium")
        if (req.optBoolean("lc") && isOnCellular()) q = "low"
        req.put("q", q)
        pendingReq = req
        // A request nobody approved in time is dropped, so a late "Start now" doesn't start a dead session.
        main.postDelayed({ if (pendingReq === req) pendingReq = null }, 90_000)
        if (share != null) {
            startHostSession(req)
        } else {
            signaling.send(primary.id, JSONObject().put("t", "consent_wait").put("sid", req.optString("sid")))
            requestConsent(userInitiated = false)
        }
    }

    /** Ask Android for screen-capture permission (Android shows its own "Start now" dialog). */
    fun requestConsent(userInitiated: Boolean) {
        if (share != null) return
        val i = Intent(this, ConsentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        // Opening a screen from the background is allowed because we can draw over other apps.
        val canPop = userInitiated || Settings.canDrawOverlays(this)
        if (canPop) runCatching { startActivity(i) }
        if (!userInitiated) {
            // Fallback (and for a locked screen): a notification to tap.
            val pi = PendingIntent.getActivity(this, 3, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val n = NotificationCompat.Builder(this, CH_ALERT)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("${peerName(prefs.peers().firstOrNull()?.id)} wants to view this screen")
                .setContentText("Tap to allow screen sharing")
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()
            nm().notify(CONSENT_NOTIF_ID, n)
        }
    }

    private fun onProjectionOk(code: Int, data: Intent) {
        nm().cancel(CONSENT_NOTIF_ID)
        if (share != null) {
            // Already sharing (a second approval arrived): keep the current capture, drop the new token.
            pendingReq?.let { startHostSession(it) }
            return
        }
        // Android 14+: the service must be a mediaProjection foreground service before capture starts.
        goForeground(withMedia = true)
        val q = Quality.of(pendingReq?.optString("q") ?: "medium")
        share = try {
            ScreenShare(this, code, data, q) { sh -> main.post { onShareStopped(sh) } }
        } catch (e: Exception) {
            Log.w(tag, "could not start capture", e)
            goForeground()
            null
        }
        sendStatus("status")
        pendingReq?.let { if (share != null) startHostSession(it) }
        stateChanged()
    }

    private fun onProjectionDenied() {
        nm().cancel(CONSENT_NOTIF_ID)
        val req = pendingReq ?: return
        pendingReq = null
        prefs.peers().firstOrNull()?.let {
            signaling.send(it.id, JSONObject().put("t", "view_denied").put("sid", req.optString("sid"))
                .put("reason", "${prefs.deviceName} declined screen sharing"))
        }
    }

    private fun startHostSession(req: JSONObject) {
        val sh = share ?: return
        val primary = prefs.peers().firstOrNull() ?: return
        pendingReq = null
        hostSession?.close()
        val q = Quality.of(req.optString("q", "medium"))
        sh.setQuality(q)
        val ice = req.optString("ice").takeIf { it.startsWith("[") } ?: prefs.iceJson()
        val s = Session(req.getString("sid"), primary.id, ice, sessionCallbacks)
        hostSession = s
        s.addVideo(sh.track, q.bitrate, q.fps)
        s.startOffer()
        s.startWatchdog()
        sh.resume()
        stateChanged()
    }

    fun shareOff() {
        hostSession?.let {
            signaling.send(it.peerId, JSONObject().put("t", "stop").put("sid", it.sid))
            it.close()
        }
        share?.stop() ?: onShareStopped(null)
    }

    fun disconnectViewer() {
        hostSession?.let {
            signaling.send(it.peerId, JSONObject().put("t", "stop").put("sid", it.sid))
            it.close()
        }
    }

    private fun onShareStopped(sh: ScreenShare?) {
        if (sh != null && sh !== share) return // an older share that was replaced
        if (destroyed) return
        share = null
        hostSession?.close()
        goForeground()
        sendStatus("status")
        stateChanged()
    }

    private fun onControlFromPrimary(msg: JSONObject) {
        val s = hostSession ?: return
        if (!prefs.allowControl) {
            warnCtl(s, "ctl_off"); return
        }
        val svc = ControlService.instance ?: run { warnCtl(s, "ctl_unavail"); return }
        runCatching { svc.handle(msg) }.onFailure { Log.w(tag, "control failed", it) }
    }

    private fun warnCtl(s: Session, t: String) {
        val now = System.currentTimeMillis()
        if (now - lastCtlWarning < 3000) return
        lastCtlWarning = now
        s.sendControl(JSONObject().put("t", t))
    }

    // ================= notifications =================

    private fun nm() = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

    private fun createChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        nm().createNotificationChannel(NotificationChannel(CH_LINK, "Background link", NotificationManager.IMPORTANCE_LOW))
        nm().createNotificationChannel(NotificationChannel(CH_ALERT, "Share requests and linking", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun goForeground(withMedia: Boolean = share != null) {
        var types = 0
        if (Build.VERSION.SDK_INT >= 29) {
            types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            if (withMedia) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        }
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), types)
        } catch (e: Exception) {
            Log.w(tag, "startForeground with types $types failed", e)
            runCatching {
                ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(),
                    if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0)
            }
        }
    }

    private fun statusLine(): String {
        if (!::signaling.isInitialized) return "Starting…"
        val net = if (signaling.cloudConnected) "online" else "offline (local Wi-Fi only)"
        return if (prefs.isPrimary) {
            val n = prefs.peers().count { signaling.isOnline(it.id) }
            val v = view?.let { " · viewing ${peerName(it.peerId)}" } ?: ""
            "Primary · $net · $n of ${prefs.peers().size} devices reachable$v"
        } else {
            val p = prefs.peers().firstOrNull()
            when {
                p == null -> "Not linked yet"
                hostSession != null -> "Screen being viewed by ${p.name}"
                share != null -> "Sharing on, ready for ${p.name}"
                else -> "Linked to ${p.name} · $net · sharing off"
            }
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        fun svc(action: String, rc: Int) = PendingIntent.getService(this, rc,
            Intent(this, LinkService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = NotificationCompat.Builder(this, CH_LINK)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Cell-You-Lure")
            .setContentText(statusLine())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
        if (::prefs.isInitialized && prefs.widgetVisible) b.addAction(0, "Hide widget", svc(ACTION_HIDE_WIDGET, 10))
        else b.addAction(0, "Show widget", svc(ACTION_SHOW_WIDGET, 11))
        if (::prefs.isInitialized && !prefs.isPrimary && share != null) b.addAction(0, "Stop sharing", svc(ACTION_SHARE_OFF, 12))
        b.addAction(0, "Turn off", svc(ACTION_STOP, 13))
        return b.build()
    }

    private var lastText = ""
    private fun updateNotification() {
        val t = statusLine() + prefs.widgetVisible + (share != null)
        if (t == lastText) return
        lastText = t
        nm().notify(NOTIF_ID, buildNotification())
    }

    private fun notifyOnce(title: String, text: String) {
        nm().notify((System.currentTimeMillis() % 100000).toInt() + 100,
            NotificationCompat.Builder(this, CH_ALERT).setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title).setContentText(text).setAutoCancel(true).build())
    }
}
