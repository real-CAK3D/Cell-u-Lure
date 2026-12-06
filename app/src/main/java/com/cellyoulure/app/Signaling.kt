package com.cellyoulure.app

import android.content.Context
import org.json.JSONObject
import java.util.UUID
import kotlin.math.abs

/**
 * Sends and receives sealed connection-setup messages between linked phones, over both
 * Supabase Realtime (works on any network, including mobile data) and the local network.
 * Every message goes out on every path that is up; duplicates are dropped on arrival.
 *
 * All linked devices of one Primary share the Realtime channel "cly-<primaryId>". The channel
 * name is a random UUID only linked phones know, and every message is encrypted per device pair.
 */
class Signaling(
    ctx: Context,
    private val prefs: Prefs,
    private val onMessage: (fromId: String, msg: JSONObject) -> Unit,
    private val onStateChanged: () -> Unit,
) {
    private val me = prefs.deviceId
    private var rt: RealtimeClient? = null
    private val lan = LanLink(ctx, me, ::onEnvelope) { onStateChanged() }
    private val seen = object : LinkedHashMap<String, Long>(64, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > 1000
    }

    @Volatile var cloudOnline: Set<String> = emptySet(); private set
    @Volatile var cloudConnected = false; private set
    /** Called when the cloud channel (re)connects; the service uses it to say hello. */
    var onCloudConnected: (() -> Unit)? = null

    private fun channelOwner(): String? = if (prefs.isPrimary) me else prefs.peers().firstOrNull()?.id

    fun start() {
        lan.start()
        restartCloud()
    }

    fun restartCloud() {
        rt?.stop()
        rt = null
        cloudConnected = false
        cloudOnline = emptySet()
        val owner = channelOwner() ?: return
        rt = RealtimeClient("cly-$owner", me, object : RealtimeClient.Listener {
            override fun onBroadcast(payload: JSONObject) = onEnvelope(payload)
            override fun onPresence(online: Set<String>) { cloudOnline = online; onStateChanged() }
            override fun onConnected(connected: Boolean) {
                cloudConnected = connected
                onStateChanged()
                if (connected) onCloudConnected?.invoke()
            }
        }).also { it.start() }
    }

    fun stop() {
        rt?.stop()
        lan.stop()
    }

    fun isOnline(id: String) = cloudOnline.contains(id) || lan.isNear(id)
    fun isNearby(id: String) = lan.isNear(id)

    /** Seal [msg] for [toId] with that pair's key (or [keyOverride]) and send it on every available path. */
    fun send(toId: String, msg: JSONObject, keyOverride: String? = null): Boolean {
        val key = keyOverride ?: prefs.keyFor(toId) ?: return false
        msg.put("ts", System.currentTimeMillis())
        val id = UUID.randomUUID().toString()
        val (iv, ct) = Crypto.seal(key, msg.toString(), "$me>$toId|$id")
        val env = JSONObject().put("id", id).put("from", me).put("to", toId).put("iv", iv).put("ct", ct)
        val viaCloud = rt?.broadcast(env) ?: false
        val viaLan = lan.send(toId, env)
        return viaCloud || viaLan
    }

    private fun onEnvelope(env: JSONObject) {
        if (env.optString("to") != me) return
        val id = env.optString("id")
        val from = env.optString("from")
        val iv = env.optString("iv")
        val ct = env.optString("ct")
        if (id.isEmpty() || from.isEmpty()) return
        synchronized(seen) {
            if (seen.containsKey(id)) return
            seen[id] = System.currentTimeMillis()
        }
        val aad = "$from>$me|$id"
        var plain = prefs.peer(from)?.let { Crypto.open(it.key, iv, ct, aad) }
        // Another member of the group (Secondary <-> Secondary).
        if (plain == null) plain = prefs.groupKey?.let { Crypto.open(it, iv, ct, aad) }
        var pendingKey: String? = null
        if (plain == null && prefs.isPrimary) {
            // A brand-new Secondary saying hello with the key from a pairing code we issued.
            for (p in prefs.pendingCodes()) {
                plain = Crypto.open(p.key, iv, ct, aad)
                if (plain != null) { pendingKey = p.key; break }
            }
        }
        val msg = plain?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return
        if (abs(System.currentTimeMillis() - msg.optLong("ts")) > 10 * 60_000) return // stale/replayed
        if (pendingKey != null) msg.put("_pendingKey", pendingKey)
        onMessage(from, msg)
    }
}
