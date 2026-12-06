package com.cellyoulure.app

import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Minimal Supabase Realtime (Phoenix channels) client: one channel, broadcast + presence.
 * Reconnects with backoff. Used only to pass small sealed connection-setup messages;
 * video never goes through Supabase.
 */
class RealtimeClient(
    channel: String,
    private val presenceKey: String,
    private val listener: Listener,
) {
    interface Listener {
        fun onBroadcast(payload: JSONObject)
        fun onPresence(online: Set<String>)
        fun onConnected(connected: Boolean)
    }

    private val tag = "CLY-RT"
    private val topic = "realtime:$channel"
    // The Phoenix heartbeat (every 25 s) is the only keepalive, to keep radio wake-ups down.
    private val http = OkHttpClient.Builder().readTimeout(0, TimeUnit.SECONDS).build()
    private val thread = HandlerThread("cly-realtime").apply { start() }
    private val handler = Handler(thread.looper)

    private var ws: WebSocket? = null
    private var ref = 0
    private var joinRef = ""
    @Volatile private var joined = false
    @Volatile private var closed = false
    private var backoff = 1000L
    private val presence = HashMap<String, MutableSet<String>>() // key -> phx_refs

    private val heartbeat = object : Runnable {
        override fun run() {
            if (ws == null) return
            send("phoenix", "heartbeat", JSONObject())
            handler.postDelayed(this, 25_000)
        }
    }

    fun start() {
        closed = false
        handler.post { if (ws == null) connect() }
    }

    fun stop() {
        closed = true
        handler.post {
            handler.removeCallbacksAndMessages(null)
            ws?.close(1000, null)
            ws = null
            joined = false
            thread.quitSafely()
        }
    }

    val isJoined get() = joined

    private fun connect() {
        val key = BuildConfig.SUPABASE_ANON_KEY
        val url = BuildConfig.SUPABASE_URL.replaceFirst("https://", "wss://") +
            "/realtime/v1/websocket?apikey=$key&vsn=1.0.0"
        val sock = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                handler.post {
                    if (webSocket != ws) return@post
                    backoff = 1000
                    val cfg = JSONObject()
                        .put("broadcast", JSONObject().put("self", false).put("ack", false))
                        .put("presence", JSONObject().put("key", presenceKey))
                        .put("private", false)
                    joinRef = send(topic, "phx_join", JSONObject().put("config", cfg).put("access_token", key))
                    handler.removeCallbacks(heartbeat)
                    handler.postDelayed(heartbeat, 25_000)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handler.post { if (webSocket == ws) runCatching { handle(JSONObject(text)) }.onFailure { Log.w(tag, "bad msg", it) } }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handler.post { drop(webSocket) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.i(tag, "socket failure: ${t.message}")
                handler.post { drop(webSocket) }
            }
        })
        ws = sock
    }

    private fun drop(sock: WebSocket) {
        if (sock != ws) return
        ws = null
        joined = false
        handler.removeCallbacks(heartbeat)
        presence.clear()
        listener.onConnected(false)
        listener.onPresence(emptySet())
        if (!closed) {
            handler.postDelayed({ if (!closed && ws == null) connect() }, backoff)
            backoff = (backoff * 2).coerceAtMost(30_000)
        }
    }

    private fun send(t: String, event: String, payload: JSONObject): String {
        val r = (++ref).toString()
        val msg = JSONObject().put("topic", t).put("event", event).put("payload", payload).put("ref", r)
        if (t == topic) msg.put("join_ref", if (event == "phx_join") r else joinRef)
        ws?.send(msg.toString())
        return r
    }

    private fun handle(m: JSONObject) {
        if (m.optString("topic") != topic) return
        val payload = m.optJSONObject("payload") ?: JSONObject()
        when (m.optString("event")) {
            "phx_reply" -> if (m.optString("ref") == joinRef) {
                if (payload.optString("status") == "ok") {
                    joined = true
                    send(topic, "presence", JSONObject().put("type", "presence").put("event", "track")
                        .put("payload", JSONObject().put("at", System.currentTimeMillis())))
                    listener.onConnected(true)
                } else {
                    Log.w(tag, "join refused: $payload")
                    ws?.close(1000, null)
                }
            }
            "broadcast" -> payload.optJSONObject("payload")?.let { listener.onBroadcast(it) }
            "presence_state" -> {
                presence.clear()
                payload.keys().forEach { k -> presence[k] = refsOf(payload.optJSONObject(k)) }
                listener.onPresence(presence.keys.toSet())
            }
            "presence_diff" -> {
                payload.optJSONObject("joins")?.let { j ->
                    j.keys().forEach { k -> presence.getOrPut(k) { HashSet() }.addAll(refsOf(j.optJSONObject(k))) }
                }
                payload.optJSONObject("leaves")?.let { l ->
                    l.keys().forEach { k ->
                        presence[k]?.removeAll(refsOf(l.optJSONObject(k)))
                        if (presence[k].isNullOrEmpty()) presence.remove(k)
                    }
                }
                listener.onPresence(presence.keys.toSet())
            }
            "phx_error", "phx_close" -> ws?.let { it.cancel(); drop(it) }
        }
    }

    private fun refsOf(o: JSONObject?): MutableSet<String> {
        val out = HashSet<String>()
        val metas = o?.optJSONArray("metas") ?: return out
        for (i in 0 until metas.length()) out.add(metas.optJSONObject(i)?.optString("phx_ref") ?: "")
        return out
    }

    /** Returns false if not currently connected. */
    fun broadcast(payload: JSONObject): Boolean {
        if (!joined) return false
        handler.post {
            send(topic, "broadcast", JSONObject().put("type", "broadcast").put("event", "sig").put("payload", payload))
        }
        return true
    }
}
