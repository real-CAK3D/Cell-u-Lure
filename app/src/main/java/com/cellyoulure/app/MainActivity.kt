package com.cellyoulure.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Setup screen: pick a role, grant permissions, pair devices, settings. */
@SuppressLint("SetTextI18n", "BatteryLife")
class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var root: LinearLayout
    private val main = Handler(Looper.getMainLooper())
    private val density by lazy { resources.displayMetrics.density }
    private fun dp(v: Int) = (v * density).toInt()

    // Pairing code currently on screen (Primary)
    private var shownCode: String? = null
    private var shownCodeExpires = 0L
    private var codeView: TextView? = null
    private var busy = false
    /** The relay fields are only shown while editing: Android 15+ hides a whole app from screen sharing
     *  while a password field is on screen ("Screen content hidden for security"). */
    private var editRelay = false

    // Don't rebuild while the user is typing in a field (it would wipe what they typed).
    private val onHub: () -> Unit = { if (currentFocus !is EditText) rebuild() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(40))
        }
        setContentView(ScrollView(this).apply { addView(root); isFillViewport = true })
    }

    override fun onResume() {
        super.onResume()
        Hub.listen(onHub)
        if (prefs.role != null && prefs.serviceEnabled && Hub.service == null) LinkService.start(this@MainActivity)
        rebuild()
        main.post(countdown)
    }

    override fun onPause() {
        super.onPause()
        Hub.unlisten(onHub)
        main.removeCallbacks(countdown)
    }

    private val countdown = object : Runnable {
        override fun run() {
            codeView?.let { v ->
                val left = (shownCodeExpires - System.currentTimeMillis()) / 1000
                if (shownCode != null && left > 0) {
                    v.text = "${shownCode!!.chunked(3).joinToString(" ")}\nexpires in ${left / 60}:${"%02d".format(left % 60)}"
                } else if (shownCode != null) {
                    shownCode = null; rebuild()
                }
            }
            main.postDelayed(this, 1000)
        }
    }

    // ------------------------------------------------------------------ UI helpers

    private fun text(s: String, size: Float = 14f, color: Int = 0xFFCDD5E0.toInt(), bold: Boolean = false) =
        TextView(this).apply {
            text = s; textSize = size; setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setLineSpacing(0f, 1.15f)
        }

    private fun button(s: String, primary: Boolean = false, onClick: () -> Unit) = TextView(this).apply {
        text = s; textSize = 15f; gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = GradientDrawable().apply {
            cornerRadius = dp(12).toFloat()
            setColor(if (primary) 0xFF2FBF71.toInt() else 0xFF2A313D.toInt())
        }
        setOnClickListener { onClick() }
    }

    private fun card(title: String, body: LinearLayout.() -> Unit) {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(14))
            background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(0xFF161B23.toInt()) }
        }
        c.addView(text(title, 16f, Color.WHITE, bold = true))
        c.body()
        root.addView(c, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
    }

    private fun LinearLayout.add(v: View, top: Int = 8) {
        addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) })
    }

    private fun LinearLayout.hrow(vararg views: View, top: Int = 8) {
        val r = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
        views.forEachIndexed { i, v ->
            r.addView(v, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { if (i > 0) leftMargin = dp(8) })
        }
        add(r, top)
    }

    private fun field(hint: String, value: String = "", password: Boolean = false) = EditText(this).apply {
        this.hint = hint; setText(value); textSize = 15f
        setTextColor(Color.WHITE); setHintTextColor(0xFF6B7686.toInt())
        isSingleLine = true
        if (password) inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    }

    private fun check(label: String, ok: Boolean, fix: String, onFix: () -> Unit): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(text((if (ok) "✓  " else "•  ") + label, 14f, if (ok) 0xFF2FBF71.toInt() else 0xFFE0A030.toInt()),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (!ok) row.addView(button(fix) { onFix() })
        return row
    }

    // ------------------------------------------------------------------ screens

    private fun rebuild() {
        root.removeAllViews()
        codeView = null
        root.addView(text("Cell-u-Lure", 26f, Color.WHITE, bold = true))
        val svc = Hub.service
        if (prefs.role == null) { roleChooser(); return }

        root.addView(text(
            (if (prefs.isPrimary) "Primary · hands out pairing codes" else "Secondary · linked through the Primary") +
                " · every linked phone can view and control the others" +
                "\n" + when {
                    svc == null -> "Background link is off"
                    svc.signaling.cloudConnected -> "Background link is on · online"
                    else -> "Background link is on · no internet (same Wi-Fi only)"
                }, 13f, 0xFF9FB0C4.toInt()))

        card("This phone") {
            val name = field("Device name", prefs.deviceName)
            add(name)
            hrow(
                button("Save name") {
                    prefs.deviceName = name.text.toString().ifBlank { prefs.deviceName }
                    Hub.service?.let { it.broadcastGroup(); it.broadcastStatus(); if (!prefs.isPrimary) it.reload() }
                    Toast.makeText(this@MainActivity, "Saved", Toast.LENGTH_SHORT).show()
                },
                if (svc == null) button("Turn on", primary = true) {
                    prefs.serviceEnabled = true
                    LinkService.start(this@MainActivity)
                } else button("Turn off") {
                    prefs.serviceEnabled = false
                    LinkService.stop(this@MainActivity)
                },
            )
            if (svc != null) add(button(if (prefs.widgetVisible) "Hide floating widget" else "Show floating widget") {
                svc.setWidgetVisible(!prefs.widgetVisible)
            })
        }

        permissionsCard()
        if (prefs.isPrimary) addDeviceCard() else linkCard()
        devicesCard()
        sharingCard()
        qualityCard()
        if (prefs.isPrimary) relayCard()

        card("How phones connect") {
            add(text("Same Wi-Fi: found automatically, works even without internet.\n" +
                "Tailscale: works automatically when both phones are on it.\n" +
                "Anywhere else (mobile data): works over the internet. Some carriers block direct connections; " +
                "if a view keeps failing on mobile data, add a relay (TURN) server under Connection settings on the Primary.",
                13f))
        }

        card("Start over") {
            add(text("Change this phone's role. Removes all links on this phone.", 13f))
            add(button("Reset this phone") {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Reset this phone?")
                    .setMessage("All links will be removed and you can pick a new role.")
                    .setPositiveButton("Reset") { _, _ ->
                        LinkService.stop(this@MainActivity)
                        prefs.resetAll()
                        main.postDelayed({ rebuild() }, 300)
                    }
                    .setNegativeButton("Cancel", null).show()
            })
        }
    }

    private fun roleChooser() {
        card("What is this phone?") {
            add(text("Pick one phone as the Primary: it hands out the one-time codes that link the others. " +
                "Every other phone is a Secondary. Once linked, any phone can view and control any other.", 14f))
            val name = field("Name for this phone", prefs.deviceName)
            add(name, 12)
            add(button("This is the Primary", primary = true) {
                prefs.deviceName = name.text.toString().ifBlank { prefs.deviceName }
                prefs.role = Prefs.PRIMARY
                prefs.serviceEnabled = true
                LinkService.start(this@MainActivity)
                rebuild()
            }, 12)
            add(button("This is a Secondary") {
                prefs.deviceName = name.text.toString().ifBlank { prefs.deviceName }
                prefs.role = Prefs.SECONDARY
                prefs.serviceEnabled = true
                LinkService.start(this@MainActivity)
                rebuild()
            })
        }
    }

    private fun permissionsCard() {
        val overlay = Settings.canDrawOverlays(this)
        val notif = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val battery = (getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)
        val a11y = ControlService.isEnabled(this)
        val allOk = overlay && notif && battery && a11y

        card(if (allOk) "Permissions ✓" else "Permissions needed") {
            add(check("Floating widget (draw over apps)", overlay, "Allow") {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            })
            add(check("Notifications", notif, "Allow") {
                if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
            })
            add(check("Keep running in background (battery)", battery, "Allow") {
                runCatching {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                }.onFailure { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            })
            run {
                add(check("Let other phones control this one (Accessibility)", a11y, "Open") {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                })
                if (!a11y) {
                    add(text("1. Tap Open, go to Installed apps → Cell-u-Lure and try to turn it on. If Android says " +
                        "\"App was denied access\" / \"Restricted setting\", tap Close. (This step is what unlocks step 2.)\n" +
                        "2. Tap Open App info below, then ⋮ at the top right → Allow restricted settings.\n" +
                        "3. Come back to Accessibility and turn Cell-u-Lure on.\n" +
                        "Samsung: if ⋮ has no \"Allow restricted settings\", turn off Auto Blocker " +
                        "(Settings → Security and privacy → Auto Blocker), repeat, then turn it back on.\n" +
                        "Still stuck? Install the app with Obtainium or ADB instead of the browser; those installs aren't restricted.",
                        12f, 0xFF9FB0C4.toInt()))
                    add(button("Open App info") {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                    })
                }
            }
            if (!battery) add(text("Samsung, Xiaomi, OnePlus and similar phones also have their own battery settings: " +
                "set Cell-u-Lure to \"Unrestricted\" there, or Android may stop it in the background.", 12f, 0xFF9FB0C4.toInt()))
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        rebuild()
    }

    // ---------------- Pairing ----------------

    private fun addDeviceCard() {
        card("Add a phone") {
            add(text("On the new phone, install Cell-u-Lure, choose \"This is a Secondary\", and enter this code. " +
                "Each code works once and expires after 10 minutes.", 13f))
            if (shownCode != null) {
                val cv = text("", 34f, Color.WHITE, bold = true).apply { gravity = Gravity.CENTER; letterSpacing = 0.1f }
                codeView = cv
                add(cv, 12)
                add(text("Keep this phone's background link on until the new phone shows up below.", 12f, 0xFF9FB0C4.toInt()))
            }
            add(button(if (busy) "Getting a code…" else if (shownCode != null) "New code" else "Get a pairing code", primary = true) {
                if (busy) return@button
                busy = true; rebuild()
                Thread {
                    val key = Crypto.newKey()
                    val r = runCatching { PairingApi.create(prefs.deviceId, prefs.deviceName, key) }
                    runOnUiThread {
                        busy = false
                        r.onSuccess {
                            prefs.addPending(PendingCode(it.code, key, System.currentTimeMillis() + 24 * 3600_000L))
                            shownCode = it.code
                            shownCodeExpires = it.expiresAt
                            if (Hub.service == null) { prefs.serviceEnabled = true; LinkService.start(this@MainActivity) }
                        }.onFailure {
                            Toast.makeText(this@MainActivity, "Couldn't get a code: ${it.message}", Toast.LENGTH_LONG).show()
                        }
                        rebuild()
                    }
                }.start()
            }, 12)
        }
    }

    private fun linkCard() {
        val svc = Hub.service
        val primary = prefs.peers().firstOrNull()
        card(if (primary == null) "Link to your Primary phone" else "Linked") {
            if (primary == null) {
                add(text("On the Primary phone, tap \"Get a pairing code\", then enter it here.", 13f))
                val code = field("6-character code").apply {
                    filters = arrayOf(InputFilter.AllCaps(), InputFilter.LengthFilter(8))
                    textSize = 22f; gravity = Gravity.CENTER
                }
                add(code, 10)
                add(button(if (busy) "Linking…" else "Link", primary = true) {
                    if (busy) return@button
                    val c = code.text.toString().trim()
                    if (c.length < 6) { Toast.makeText(this@MainActivity, "Enter the 6-character code", Toast.LENGTH_SHORT).show(); return@button }
                    busy = true; rebuild()
                    Thread {
                        val r = runCatching { PairingApi.redeem(c) }
                        runOnUiThread {
                            busy = false
                            r.onSuccess {
                                prefs.savePeers(listOf(Peer(it.primaryId, it.primaryName, it.pairKey)))
                                prefs.saveMembers(emptyList())
                                prefs.groupKey = null
                                prefs.groupEpoch = 0
                                prefs.receivedIce = null
                                prefs.serviceEnabled = true
                                if (Hub.service == null) LinkService.start(this@MainActivity) else LinkService.command(this@MainActivity, LinkService.ACTION_RELOAD)
                                Toast.makeText(this@MainActivity, "Linked to ${it.primaryName}", Toast.LENGTH_SHORT).show()
                            }.onFailure {
                                Toast.makeText(this@MainActivity, "Couldn't link: ${it.message}", Toast.LENGTH_LONG).show()
                            }
                            rebuild()
                        }
                    }.start()
                }, 10)
            } else {
                val online = svc?.signaling?.isOnline(primary.id) == true
                add(text("Primary: ${primary.name}  ${if (online) "● online" else "○ not reachable"}", 15f, Color.WHITE, bold = true))
                if (svc != null && !svc.primaryAcked) add(text("Joining the group… make sure the app is on on ${primary.name}.", 12f, 0xFFE0A030.toInt()))
                add(button("Leave the group") {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Leave the group?")
                        .setMessage("This phone stops seeing the others and they stop seeing it. It will need a new code to rejoin.")
                        .setPositiveButton("Leave") { _, _ ->
                            Hub.service?.leaveGroup() ?: run {
                                prefs.savePeers(emptyList()); prefs.saveMembers(emptyList()); prefs.groupKey = null
                            }
                            rebuild()
                        }
                        .setNegativeButton("Cancel", null).show()
                })
            }
        }
    }

    // ---------------- Devices (any phone can view any other) ----------------

    private fun devicesCard() {
        val svc = Hub.service
        val list = prefs.others()
        if (!prefs.isPrimary && prefs.peers().isEmpty()) return
        card("Phones you can view") {
            if (list.isEmpty()) add(text(if (prefs.isPrimary) "None yet. Get a pairing code above." else "Waiting for the group list…", 13f))
            list.forEach { m ->
                val online = svc?.signaling?.isOnline(m.id) == true
                val near = svc?.signaling?.isNearby(m.id) == true
                val st = svc?.peerStatus?.get(m.id)
                val isPrimaryPhone = !prefs.isPrimary && prefs.peers().firstOrNull()?.id == m.id
                val detail = buildString {
                    append(if (online) "online" else "offline")
                    if (isPrimaryPhone) append(" · Primary")
                    if (near) append(" · same Wi-Fi")
                    if (st != null) {
                        append(if (st.optBoolean("share")) " · sharing on" else " · sharing off")
                        append(if (!st.optBoolean("a11y")) " · control not set up" else if (st.optBoolean("control")) " · control allowed" else " · control blocked")
                    }
                }
                add(text("${if (online) "●" else "○"}  ${m.name}", 15f, if (online) Color.WHITE else 0xFF8792A2.toInt(), bold = true), 12)
                add(text(detail, 12f, 0xFF9FB0C4.toInt()), 2)
                val viewBtn = button("View") {
                    val s = Hub.service ?: run { Toast.makeText(this@MainActivity, "Turn on the background link first", Toast.LENGTH_SHORT).show(); return@button }
                    if (!Settings.canDrawOverlays(this@MainActivity)) {
                        Toast.makeText(this@MainActivity, "Allow the floating widget first", Toast.LENGTH_SHORT).show(); return@button
                    }
                    s.selectPeer(m.id)
                    s.showPanel()
                    s.startView()
                    moveTaskToBack(true)
                }
                if (prefs.isPrimary) hrow(viewBtn, button("Remove") {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Remove ${m.name}?")
                        .setMessage("It leaves the group, the group's key is replaced, and it will need a new code to link again.")
                        .setPositiveButton("Remove") { _, _ ->
                            Hub.service?.removeDevice(m.id) ?: prefs.removePeer(m.id)
                            rebuild()
                        }
                        .setNegativeButton("Cancel", null).show()
                }) else hrow(viewBtn)
            }
        }
    }

    // ---------------- This phone being viewed ----------------

    private fun sharingCard() {
        val svc = Hub.service
        if (prefs.others().isEmpty()) return
        card("Sharing and control (this phone)") {
            val sharing = svc?.share != null
            val viewers = svc?.viewerNames().orEmpty()
            add(text(
                when {
                    viewers.isNotEmpty() -> "Being viewed by ${viewers.joinToString()} right now."
                    sharing -> "Screen sharing is ON. Linked phones can view this screen without asking until you turn it off."
                    else -> "Screen sharing is OFF. When another phone asks to view, Android shows a \"Start now\" prompt here " +
                        "that someone has to tap. Turn sharing on in advance so no tap is needed later."
                }, 13f))
            add(button(if (sharing) "Turn sharing off" else "Turn sharing on", primary = !sharing) {
                if (svc == null) { Toast.makeText(this@MainActivity, "Turn on the background link first", Toast.LENGTH_SHORT).show(); return@button }
                if (sharing) svc.shareOff() else svc.requestConsent(userInitiated = true)
            })
            val cb = CheckBox(this@MainActivity).apply {
                text = "Allow linked phones to control this phone"; setTextColor(0xFFCDD5E0.toInt())
                isChecked = prefs.allowControl
                setOnCheckedChangeListener { _, v -> prefs.allowControl = v; Hub.service?.broadcastStatus() }
            }
            add(cb)
        }
    }

    // ---------------- Settings ----------------

    private fun qualityCard() {
        card("Video quality (when this phone views)") {
            add(text("Higher quality looks sharper but uses more data (roughly 250 MB/hour on Low, 700 MB/hour on Medium, 1.3 GB/hour on High).", 13f))
            val opts = listOf("low" to "Low", "medium" to "Medium", "high" to "High")
            hrow(*opts.map { (k, label) ->
                button(if (prefs.quality == k) "✓ $label" else label, primary = prefs.quality == k) { prefs.quality = k; rebuild() }
            }.toTypedArray())
            val cb = CheckBox(this@MainActivity).apply {
                text = "Use Low automatically on mobile data"; setTextColor(0xFFCDD5E0.toInt())
                isChecked = prefs.lowOnCellular
                setOnCheckedChangeListener { _, v -> prefs.lowOnCellular = v }
            }
            add(cb)
        }
    }

    private fun relayCard() {
        card("Connection settings (optional relay)") {
            add(text("Only needed if viewing over mobile data keeps failing. A TURN relay forwards the encrypted video when the " +
                "carrier blocks a direct connection. Paste the details from a TURN provider (for example Metered or Cloudflare). " +
                "These are sent to every linked phone automatically.", 13f))
            if (!editRelay) {
                add(text(if (prefs.turnUrl.isEmpty()) "No relay set." else "Relay: ${prefs.turnUrl}", 13f, 0xFF9FB0C4.toInt()))
                add(button(if (prefs.turnUrl.isEmpty()) "Add a relay" else "Edit relay") { editRelay = true; rebuild() })
                return@card
            }
            add(text("While the password box is on screen, Android hides this app from anyone viewing this phone.", 12f, 0xFFE0A030.toInt()))
            val url = field("turn:host:3478 (comma-separate several)", prefs.turnUrl)
            val user = field("Username", prefs.turnUser)
            val pass = field("Password / credential", prefs.turnPass, password = true)
            add(url); add(user, 4); add(pass, 4)
            hrow(button("Save relay", primary = true) {
                prefs.turnUrl = url.text.toString(); prefs.turnUser = user.text.toString(); prefs.turnPass = pass.text.toString()
                Hub.service?.broadcastGroup()
                editRelay = false; rebuild()
                Toast.makeText(this@MainActivity, "Saved", Toast.LENGTH_SHORT).show()
            }, button("Cancel") { editRelay = false; rebuild() })
        }
    }
}
