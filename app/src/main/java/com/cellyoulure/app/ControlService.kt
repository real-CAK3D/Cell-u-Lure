package com.cellyoulure.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

/**
 * Carries out the Primary's taps, swipes, keys and typing on this (Secondary) phone.
 * Only receives commands from LinkService, which only accepts them from the paired Primary
 * over an encrypted WebRTC data channel, and only while "Allow control" is on.
 *
 * Coordinates arrive normalised (0..1) against the shared video frame, which always has the
 * same aspect ratio as this phone's screen in its current rotation.
 */
class ControlService : AccessibilityService() {

    companion object {
        @Volatile var instance: ControlService? = null
            private set

        fun isEnabled(ctx: Context): Boolean {
            val want = ComponentName(ctx, ControlService::class.java)
            val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            return list.split(':').any { ComponentName.unflattenFromString(it.trim()) == want }
        }
    }

    override fun onServiceConnected() { instance = this; Hub.changed() }
    override fun onDestroy() { instance = null; Hub.changed(); super.onDestroy() }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    fun handle(msg: JSONObject) {
        val m = ScreenShare.realMetrics(this)
        val w = m.widthPixels.toFloat()
        val h = m.heightPixels.toFloat()
        fun px(x: Double) = (x.toFloat() * w).coerceIn(0f, w - 1)
        fun py(y: Double) = (y.toFloat() * h).coerceIn(0f, h - 1)

        when (msg.optString("t")) {
            "tap" -> stroke(Path().apply { moveTo(px(msg.optDouble("x")), py(msg.optDouble("y"))) }, 50)
            "long" -> stroke(Path().apply { moveTo(px(msg.optDouble("x")), py(msg.optDouble("y"))) },
                msg.optLong("ms", 700).coerceIn(400, 3000))
            "swipe" -> {
                val pts = msg.optJSONArray("pts") ?: return
                if (pts.length() < 2) return
                val path = Path()
                for (i in 0 until pts.length()) {
                    val p = pts.optJSONArray(i) ?: continue
                    val x = px(p.optDouble(0)); val y = py(p.optDouble(1))
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                stroke(path, msg.optLong("ms", 300).coerceIn(60, 5000))
            }
            "key" -> performGlobalAction(
                when (msg.optString("k")) {
                    "back" -> GLOBAL_ACTION_BACK
                    "home" -> GLOBAL_ACTION_HOME
                    "recents" -> GLOBAL_ACTION_RECENTS
                    "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
                    "quick" -> GLOBAL_ACTION_QUICK_SETTINGS
                    "power" -> GLOBAL_ACTION_POWER_DIALOG
                    "lock" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN else return
                    else -> return
                }
            )
            "text" -> editFocused { old -> old + msg.optString("s") }
            "backspace" -> editFocused { old -> if (old.isEmpty()) old else old.substring(0, old.length - 1) }
            "enter" -> {
                val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
                if (Build.VERSION.SDK_INT >= 30) {
                    node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                } else {
                    editFocused { old -> old + "\n" }
                }
            }
        }
    }

    private fun stroke(path: Path, ms: Long) {
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms)).build()
        dispatchGesture(g, null, null)
    }

    private fun editFocused(change: (String) -> String) {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        if (!node.isEditable) return
        val current = if (node.isShowingHintText) "" else (node.text?.toString() ?: "")
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, change(current))
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }
}
