package com.cellyoulure.app

import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** A linked device. On the Primary these are the Secondaries; on a Secondary it is the one Primary. */
data class Peer(val id: String, val name: String, val key: String)

/** Another phone in the group (any phone can view any other). */
data class Member(val id: String, val name: String)

/** A pairing code this Primary handed out and is waiting for a Secondary to use. */
data class PendingCode(val code: String, val key: String, val expiresAt: Long)

class Prefs(ctx: Context) {
    private val sp = ctx.applicationContext.getSharedPreferences("cly", Context.MODE_PRIVATE)

    companion object {
        const val PRIMARY = "primary"
        const val SECONDARY = "secondary"
    }

    val deviceId: String
        get() = sp.getString("device_id", null)
            ?: UUID.randomUUID().toString().also { sp.edit().putString("device_id", it).apply() }

    var role: String?
        get() = sp.getString("role", null)
        set(v) = sp.edit().putString("role", v).apply()

    val isPrimary get() = role == PRIMARY

    var deviceName: String
        get() = sp.getString("device_name", null) ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        set(v) = sp.edit().putString("device_name", v.take(40)).apply()

    var serviceEnabled: Boolean
        get() = sp.getBoolean("service_enabled", false)
        set(v) = sp.edit().putBoolean("service_enabled", v).apply()

    var widgetVisible: Boolean
        get() = sp.getBoolean("widget_visible", true)
        set(v) = sp.edit().putBoolean("widget_visible", v).apply()

    /** Secondary: whether the Primary may send taps/keys. */
    var allowControl: Boolean
        get() = sp.getBoolean("allow_control", true)
        set(v) = sp.edit().putBoolean("allow_control", v).apply()

    /** Primary: low / medium / high. */
    var quality: String
        get() = sp.getString("quality", "medium")!!
        set(v) = sp.edit().putString("quality", v).apply()

    /** Primary: drop to low quality when either phone is on mobile data. */
    var lowOnCellular: Boolean
        get() = sp.getBoolean("low_on_cellular", true)
        set(v) = sp.edit().putBoolean("low_on_cellular", v).apply()

    var turnUrl: String
        get() = sp.getString("turn_url", "")!!
        set(v) = sp.edit().putString("turn_url", v.trim()).apply()
    var turnUser: String
        get() = sp.getString("turn_user", "")!!
        set(v) = sp.edit().putString("turn_user", v.trim()).apply()
    var turnPass: String
        get() = sp.getString("turn_pass", "")!!
        set(v) = sp.edit().putString("turn_pass", v.trim()).apply()

    /** Secondary: ICE (STUN/TURN) servers last received from the Primary, as JSON. */
    var receivedIce: String?
        get() = sp.getString("received_ice", null)
        set(v) = sp.edit().putString("received_ice", v).apply()

    /** ICE servers as a JSON array: [{urls:[...], username, credential}] */
    fun iceJson(): String {
        if (!isPrimary) receivedIce?.let { return it }
        val arr = JSONArray()
        arr.put(JSONObject().put("urls", JSONArray().put("stun:stun.l.google.com:19302").put("stun:stun.cloudflare.com:3478")))
        if (turnUrl.isNotEmpty()) {
            val urls = JSONArray()
            turnUrl.split(",", " ").map { it.trim() }.filter { it.isNotEmpty() }.forEach { urls.put(it) }
            arr.put(JSONObject().put("urls", urls).put("username", turnUser).put("credential", turnPass))
        }
        return arr.toString()
    }

    fun peers(): List<Peer> {
        val arr = JSONArray(sp.getString("peers", "[]"))
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Peer(o.getString("id"), o.getString("name"), o.getString("key"))
        }
    }

    fun peer(id: String): Peer? = peers().firstOrNull { it.id == id }

    @Synchronized
    fun savePeers(list: List<Peer>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name).put("key", it.key)) }
        sp.edit().putString("peers", arr.toString()).apply()
    }

    @Synchronized
    fun upsertPeer(p: Peer) = savePeers(peers().filter { it.id != p.id } + p)

    @Synchronized
    fun removePeer(id: String) = savePeers(peers().filter { it.id != id })

    fun pendingCodes(): List<PendingCode> {
        val arr = JSONArray(sp.getString("pending", "[]"))
        val now = System.currentTimeMillis()
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            PendingCode(o.getString("code"), o.getString("key"), o.getLong("exp"))
        }.filter { it.expiresAt > now }
    }

    @Synchronized
    fun savePending(list: List<PendingCode>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("code", it.code).put("key", it.key).put("exp", it.expiresAt)) }
        sp.edit().putString("pending", arr.toString()).apply()
    }

    @Synchronized
    fun addPending(p: PendingCode) = savePending(pendingCodes() + p)

    @Synchronized
    fun removePendingKey(key: String) = savePending(pendingCodes().filter { it.key != key })

    // ---------------- Group ----------------
    // The Primary is the group's organizer. It hands every member a shared group key and the member
    // list, so Secondaries can talk to each other too. Primary <-> Secondary messages keep using that
    // device's own link key; Secondary <-> Secondary messages use the group key. Removing a device
    // replaces the group key, so the removed phone can't read anything afterwards.

    var groupKey: String?
        get() = sp.getString("group_key", null)
        set(v) = sp.edit().putString("group_key", v).apply()

    var groupEpoch: Long
        get() = sp.getLong("group_epoch", 0)
        set(v) = sp.edit().putLong("group_epoch", v).apply()

    /** Primary: create the group key on first use. */
    fun ensureGroupKey(): String = groupKey ?: Crypto.newKey().also { groupKey = it; groupEpoch = 1 }

    /** Primary: new key (after a device is removed). */
    fun rotateGroupKey() { groupKey = Crypto.newKey(); groupEpoch = groupEpoch + 1 }

    /** Secondary: member list as last sent by the Primary (includes the Primary and this phone). */
    fun members(): List<Member> {
        val arr = JSONArray(sp.getString("members", "[]"))
        return (0 until arr.length()).map { arr.getJSONObject(it).let { o -> Member(o.getString("id"), o.getString("name")) } }
    }

    fun saveMembers(list: List<Member>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("name", it.name)) }
        sp.edit().putString("members", arr.toString()).apply()
    }

    /** Every other phone in the group, i.e. the phones this one can view. */
    fun others(): List<Member> {
        if (isPrimary) return peers().map { Member(it.id, it.name) }
        val me = deviceId
        val primary = peers().firstOrNull() ?: return emptyList()
        val list = members().filter { it.id != me && it.id != primary.id }
        return listOf(Member(primary.id, primary.name)) + list
    }

    fun isMember(id: String) = others().any { it.id == id }

    /** Key for messages to [id]: its own link key if it has one, otherwise the group key. */
    fun keyFor(id: String): String? = peer(id)?.key ?: if (isMember(id)) groupKey else null

    fun resetAll() {
        val id = deviceId
        sp.edit().clear().putString("device_id", id).apply()
    }
}
