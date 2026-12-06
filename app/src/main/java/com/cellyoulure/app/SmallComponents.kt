package com.cellyoulure.app

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.app.PendingIntent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Restarts the background link after a reboot or app update, if it was on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val prefs = Prefs(ctx)
        if (prefs.serviceEnabled && prefs.role != null) LinkService.start(ctx)
    }
}

/**
 * Invisible activity that asks Android for permission to capture this screen.
 * Android always shows its own confirmation here; on Android 14+ it appears each time sharing starts.
 */
class ConsentActivity : Activity() {
    private val req = 41

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            // Whole screen only: a single-app share would go black as soon as you press Home remotely.
            val intent = if (Build.VERSION.SDK_INT >= 34)
                mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else mpm.createScreenCaptureIntent()
            runCatching { startActivityForResult(intent, req) }
                .onFailure { deliver(RESULT_CANCELED, null) }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == req) deliver(resultCode, data)
    }

    private fun deliver(code: Int, data: Intent?) {
        val i = Intent(this, LinkService::class.java)
        if (code == RESULT_OK && data != null) {
            i.action = LinkService.ACTION_PROJECTION_OK
            i.putExtra("code", code)
            i.putExtra("data", data)
        } else {
            i.action = LinkService.ACTION_PROJECTION_DENIED
        }
        // We are in the foreground here, so this is allowed on every Android version.
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        finish()
    }
}

/** Quick Settings tile: tap to show or hide the floating widget (starts the link if it is off). */
class WidgetTileService : TileService() {
    override fun onStartListening() {
        val p = Prefs(this)
        qsTile?.apply {
            state = if (Hub.service != null && p.widgetVisible) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            updateTile()
        }
    }

    override fun onClick() {
        val p = Prefs(this)
        if (p.role == null) {
            val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
            } else {
                @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
                startActivityAndCollapse(i)
            }
            return
        }
        if (Hub.service == null) {
            p.serviceEnabled = true
            p.widgetVisible = true
            LinkService.start(this)
        } else {
            LinkService.command(this, if (p.widgetVisible) LinkService.ACTION_HIDE_WIDGET else LinkService.ACTION_SHOW_WIDGET)
        }
        onStartListening()
    }
}
