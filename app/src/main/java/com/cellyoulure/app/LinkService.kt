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
 * Every phone can view and control every other phone in the group, and can be viewed.
 * The Primary is only special for pairing: it issues codes and keeps the group (members + shared
 * group key) in sync on all phones.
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

    // ---------- Viewing another phone ----------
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
    /** Latest status from each other phone: share on?, control allowed?, accessibility on? */
    val peerStatus = HashMap<String, JSONObject>()

    // ---------- Being viewed ----------
    var share: ScreenShare? = null
        private set
    /** One session per phone currently viewing this one (several can watch at once). */
    val hostSessions = LinkedHashMap<String, Session>()
    private var pendingReq: JSONObject? = null
    /** Secondary: the Primary has confirmed this phone and sent the group. */
    var primaryAcked = false
        private set
    private var lastCtlWarning = 0L
    private var destroyed = false

    private val tick = object : Runnable {
        override fun run() {
            broadcastStatus()
            main.postDelayed(this, 60_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        if (prefs.isPrimary) prefs.ensureGroupKey()
        Hub.service = this
        Rtc.init(this)
        createChannels()
        goForeground()
        selectedPeer = prefs.others().firstOrNull()?.id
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
        hostSessions.values.toList().forEach { it.close() }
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
        if (prefs.isPrimary) prefs.ensureGroupKey()
        if (prefs.others().none { it.id == selectedPeer }) selectedPeer = prefs.others().firstOrNull()?.id
        primaryAcked = false
        signaling.restartCloud()
        stateChanged()
    }

    private fun onCloudUp() {
        if (prefs.isPrimary) {
            prefs.peers().forEach { signaling.send(it.id, JSONObject().put("t", "hello_req")) }
        } else {
            sendHello()
        }
        broadcastStatus()
    }

    fun isOnCellular(): Boolean {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    fun others(): List<Member> = prefs.others()

    fun peerName(id: String?) = prefs.others().firstOrNull { it.id == id }?.name
        ?: prefs.peers().firstOrNull { it.id == id }?.name ?: "device"

    private fun isMyPrimary(id: String) = !prefs.isPrimary && prefs.peers().firstOrNull()?.id == id

    // ---------------- group (Primary keeps everyone in sync) ----------------

    private fun groupMsg(type: String): JSONObject {
        val members = org.json.JSONArray()
        members.put(JSONObject().put("id", prefs.deviceId).put("name", prefs.deviceName))
        prefs.peers().forEach { members.put(JSONObject().put("id", it.id).put("name", it.name)) }
        return JSONObject().put("t", type).put("name", prefs.deviceName).put("ice", prefs.iceJson())
            .put("key", prefs.ensureGroupKey()).put("epoch", prefs.groupEpoch).put("members", members)
    }

    /** Primary: send the current member list and group key to every linked phone. */
    fun broadcastGroup() {
        if (!prefs.isPrimary) return
        prefs.peers().forEach { signaling.send(it.id, groupMsg("group")) }
    }

    private fun applyGroup(msg: JSONObject) {
        msg.optString("ice").takeIf { it.startsWith("[") }?.let { prefs.receivedIce = it }
        val p = prefs.peers().firstOrNull() ?: return
        val n = msg.optString("name").take(40)
        if (n.isNotEmpty() && n != p.name) prefs.upsertPeer(p.copy(name = n))
        val epoch = msg.optLong("epoch")
        val key = msg.optString("key")
        if (key.isNotEmpty() && epoch >= prefs.groupEpoch) { prefs.groupKey = key; prefs.groupEpoch = epoch }
        msg.optJSONArray("members")?.let { arr ->
            prefs.saveMembers((0 until arr.length()).map { i ->
                arr.getJSONObject(i).let { Member(it.getString("id"), it.optString("name").take(40)) }
            })
        }
        // Drop state for phones that left the group.
        val ids = prefs.others().map { it.id }.toSet()
        peerStatus.keys.retainAll(ids)
        if (selectedPeer !in ids) { stopView(); selectedPeer = ids.firstOrNull() }
        hostSessions.values.filter { it.peerId !in ids }.forEach { it.close() }
        primaryAcked = true
    }

    // ---------------- status ----------------

    private fun statusMsg(type: String): JSONObject {
        val a11y = ControlService.isEnabled(this)
        return JSONObject().put("t", type).put("name", prefs.deviceName)
            .put("share", share != null).put("control", prefs.allowControl && a11y).put("a11y", a11y)
    }

    /** Tell every other phone whether this one is sharing and can be controlled. */
    fun broadcastStatus() {
        others().forEach { signaling.send(it.id, statusMsg("status")) }
    }

    private fun sendHello() {
        prefs.peers().firstOrNull()?.let { signaling.send(it.id, statusMsg("hello")) }
    }

    // ---------------- incoming messages ----------------

    private fun onSignal(from: String, msg: JSONObject) {
        if (destroyed) return
        when (msg.optString("t")) {
            "hello", "status" -> {
                if (prefs.isPrimary) {
                    val pk = msg.optString("_pendingKey").takeIf { it.isNotEmpty() }
                    val name = msg.optString("name").ifEmpty { "Phone" }.take(40)
                    val known = prefs.peer(from)
                    var groupChanged = false
                    when {
                        pk != null -> {
                            prefs.upsertPeer(Peer(from, name, pk))
                            prefs.removePendingKey(pk)
                            if (selectedPeer == null) selectedPeer = from
                            groupChanged = true
                            notifyOnce("Linked: $name", "$name joined. Every linked phone can now view it.")
                        }
                        known == null -> return
                        known.name != name -> { prefs.upsertPeer(known.copy(name = name)); groupChanged = true }
                    }
                    if (msg.optString("t") == "hello" || pk != null) signaling.send(from, groupMsg("hello_ack"))
                    if (groupChanged) broadcastGroup()
                } else if (!prefs.isMember(from)) return
                peerStatus[from] = msg
                if (selectedPeer == null) selectedPeer = from
                stateChanged()
            }
            "hello_req" -> if (isMyPrimary(from)) { sendHello(); broadcastStatus() }
            "hello_ack", "group" -> if (isMyPrimary(from)) {
                val wasAcked = primaryAcked
                applyGroup(msg)
                if (!wasAcked) broadcastStatus()
                stateChanged()
            }
            "unpair" -> if (isMyPrimary(from)) leaveGroup(notifyPrimary = false)
            "leave" -> if (prefs.isPrimary && prefs.peer(from) != null) removeDevice(from, notify = false)

            // ---- viewing ----
            "consent_wait" -> if (msg.optString("sid") == pendingSid) {
                viewState = "Waiting on ${peerName(from)}: someone must tap \"Start now\" there"
                stateChanged()
            }
            "view_denied" -> if (msg.optString("sid") == pendingSid) {
                pendingSid = null
                viewState = msg.optString("reason", "Declined")
                stateChanged()
            }
            "offer" -> if (msg.optString("sid") == pendingSid && from == selectedPeer) {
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

            // ---- being viewed ----
            "view_req" -> if (prefs.isMember(from)) handleViewRequest(from, msg)
            "answer" -> hostSessions[msg.optString("sid")]?.takeIf { it.peerId == from }?.onAnswer(msg.getString("sdp"))

            // ---- both ----
            "ice" -> {
                val sid = msg.optString("sid")
                val s = sessionFor(sid)
                if (s != null) { if (s.peerId == from) s.onRemoteIce(msg.getJSONObject("c")) }
                else if (sid == pendingSid && earlyIce.size < 50) earlyIce.add(msg.getJSONObject("c"))
            }
            "stop" -> {
                val sid = msg.optString("sid")
                sessionFor(sid)?.takeIf { it.peerId == from }?.close()
                if (pendingReq?.optString("sid") == sid) pendingReq = null
            }
        }
    }

    private fun sessionFor(sid: String): Session? = view?.takeIf { it.sid == sid } ?: hostSessions[sid]

    private val sessionCallbacks = object : Session.Callbacks {
        override fun sendSignal(peerId: String, msg: JSONObject) { signaling.send(peerId, msg) }

        override fun onRemoteVideo(s: Session, track: VideoTrack) {
            if (s != view) return
            remoteTrack = track
            overlay?.attachVideo(track)
            stateChanged()
        }

        override fun onControl(s: Session, msg: JSONObject) {
            if (hostSessions[s.sid] === s) onControlFromViewer(s, msg)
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
            if (hostSessions[s.sid] === s) {
                hostSessions.remove(s.sid)
                if (hostSessions.isEmpty()) share?.pause()
            }
            stateChanged()
        }
    }

    // ================= viewing another phone =================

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
            !sent && !prefs.isPrimary && prefs.groupKey == null -> "Still joining the group. Make sure the Primary's app is on."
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

    // ================= group membership =================

    /** Primary: remove a phone from the group and replace the group key. */
    fun removeDevice(id: String, notify: Boolean = true) {
        if (!prefs.isPrimary) return
        if (notify) signaling.send(id, JSONObject().put("t", "unpair"))
        if (view?.peerId == id) stopView()
        hostSessions.values.filter { it.peerId == id }.forEach { it.close() }
        prefs.removePeer(id)
        peerStatus.remove(id)
        prefs.rotateGroupKey()
        broadcastGroup()
        reload()
    }

    /** Secondary: leave the group (unlink from the Primary). */
    fun leaveGroup(notifyPrimary: Boolean = true) {
        val primary = prefs.peers().firstOrNull()
        if (notifyPrimary && primary != null) signaling.send(primary.id, JSONObject().put("t", "leave"))
        stopView()
        hostSessions.values.toList().forEach { it.close() }
        share?.stop()
        prefs.savePeers(emptyList())
        prefs.saveMembers(emptyList())
        prefs.groupKey = null
        prefs.groupEpoch = 0
        prefs.receivedIce = null
        peerStatus.clear()
        if (!notifyPrimary) notifyOnce("Unlinked", "The Primary phone removed this device.")
        // Give the "leave" message a moment to go out before switching channels.
        main.postDelayed({ reload() }, if (notifyPrimary) 1500 else 0)
    }

    // ================= being viewed =================

    private fun handleViewRequest(from: String, req: JSONObject) {
        var q = req.optString("q", "medium")
        if (req.optBoolean("lc") && isOnCellular()) q = "low"
        req.put("q", q).put("_from", from)
        pendingReq = req
        // A request nobody approved in time is dropped, so a late "Start now" doesn't start a dead session.
        main.postDelayed({ if (pendingReq === req) pendingReq = null }, 90_000)
        if (share != null) {
            startHostSession(req)
        } else {
            signaling.send(from, JSONObject().put("t", "consent_wait").put("sid", req.optString("sid")))
            requestConsent(userInitiated = false, requester = from)
        }
    }

    /** Ask Android for screen-capture permission (Android shows its own "Start now" dialog). */
    fun requestConsent(userInitiated: Boolean, requester: String? = null) {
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
                .setContentTitle("${peerName(requester)} wants to view this screen")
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
        broadcastStatus()
        pendingReq?.let { if (share != null) startHostSession(it) }
        stateChanged()
    }

    private fun onProjectionDenied() {
        nm().cancel(CONSENT_NOTIF_ID)
        val req = pendingReq ?: return
        pendingReq = null
        signaling.send(req.optString("_from"), JSONObject().put("t", "view_denied").put("sid", req.optString("sid"))
            .put("reason", "${prefs.deviceName} declined screen sharing"))
    }

    private fun startHostSession(req: JSONObject) {
        val sh = share ?: return
        val viewer = req.optString("_from").takeIf { it.isNotEmpty() } ?: return
        pendingReq = null
        // One session per viewer: replace that viewer's old session, keep the others.
        hostSessions.values.filter { it.peerId == viewer }.forEach { it.close() }
        val q = Quality.of(req.optString("q", "medium"))
        if (hostSessions.isEmpty()) sh.setQuality(q)
        val ice = req.optString("ice").takeIf { it.startsWith("[") } ?: prefs.iceJson()
        val s = Session(req.getString("sid"), viewer, ice, sessionCallbacks)
        hostSessions[s.sid] = s
        s.addVideo(sh.track, q.bitrate, q.fps)
        s.startOffer()
        s.startWatchdog()
        sh.resume()
        stateChanged()
    }

    fun viewerNames(): List<String> = hostSessions.values.map { peerName(it.peerId) }.distinct()

    fun shareOff() {
        disconnectViewers()
        share?.stop() ?: onShareStopped(null)
    }

    fun disconnectViewers() {
        hostSessions.values.toList().forEach {
            signaling.send(it.peerId, JSONObject().put("t", "stop").put("sid", it.sid))
            it.close()
        }
    }

    private fun onShareStopped(sh: ScreenShare?) {
        if (sh != null && sh !== share) return // an older share that was replaced
        if (destroyed) return
        share = null
        hostSessions.values.toList().forEach { it.close() }
        goForeground()
        broadcastStatus()
        stateChanged()
    }

    private fun onControlFromViewer(s: Session, msg: JSONObject) {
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
        val all = others()
        if (all.isEmpty()) return if (prefs.isPrimary) "No linked phones yet" else "Not linked yet"
        val net = if (signaling.cloudConnected) "online" else "offline (local Wi-Fi only)"
        val n = all.count { signaling.isOnline(it.id) }
        val parts = mutableListOf("$net · $n of ${all.size} phones reachable")
        view?.let { parts.add("viewing ${peerName(it.peerId)}") }
        val viewers = viewerNames()
        if (viewers.isNotEmpty()) parts.add("viewed by ${viewers.joinToString()}")
        else if (share != null) parts.add("sharing on")
        return parts.joinToString(" · ")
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
        if (share != null) b.addAction(0, "Stop sharing", svc(ACTION_SHARE_OFF, 12))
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
