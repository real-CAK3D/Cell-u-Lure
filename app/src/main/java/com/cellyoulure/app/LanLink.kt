package com.cellyoulure.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors

/**
 * Same-network path for connection-setup messages: each device advertises itself with mDNS/NSD
 * and accepts sealed messages over a small TCP socket. Lets linked phones on the same Wi-Fi
 * connect even when the internet (and so Supabase) is unreachable.
 */
class LanLink(
    ctx: Context,
    private val deviceId: String,
    private val onEnvelope: (JSONObject) -> Unit,
    private val onPeersChanged: () -> Unit,
) {
    private val tag = "CLY-LAN"
    private val type = "_cly._tcp."
    private val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val exec = Executors.newCachedThreadPool()
    private val sender = Executors.newSingleThreadExecutor() // keeps messages to a peer in order
    private val near = ConcurrentHashMap<String, InetSocketAddress>()
    private val resolveQueue = ConcurrentLinkedQueue<NsdServiceInfo>()
    @Volatile private var resolving = false
    @Volatile private var closed = false
    private var server: ServerSocket? = null
    private var lock: WifiManager.MulticastLock? = null
    private var regListener: NsdManager.RegistrationListener? = null
    private var discListener: NsdManager.DiscoveryListener? = null

    fun isNear(id: String) = near.containsKey(id)

    fun start() {
        try {
            lock = wifi.createMulticastLock("cly").apply { setReferenceCounted(false); acquire() }
            val ss = ServerSocket(0)
            server = ss
            exec.execute { acceptLoop(ss) }

            val info = NsdServiceInfo().apply {
                serviceName = "cly-$deviceId"
                serviceType = type
                port = ss.localPort
            }
            regListener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(i: NsdServiceInfo) {}
                override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) { Log.w(tag, "register failed $e") }
                override fun onServiceUnregistered(i: NsdServiceInfo) {}
                override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
            }
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, regListener)

            discListener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(t: String) {}
                override fun onDiscoveryStopped(t: String) {}
                override fun onStartDiscoveryFailed(t: String, e: Int) { Log.w(tag, "discovery failed $e") }
                override fun onStopDiscoveryFailed(t: String, e: Int) {}
                override fun onServiceFound(i: NsdServiceInfo) {
                    val id = idOf(i.serviceName) ?: return
                    if (id == deviceId) return
                    resolveQueue.add(i)
                    resolveNext()
                }
                override fun onServiceLost(i: NsdServiceInfo) {
                    val id = idOf(i.serviceName) ?: return
                    if (near.remove(id) != null) onPeersChanged()
                }
            }
            nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, discListener)
        } catch (e: Exception) {
            Log.w(tag, "LAN link unavailable", e)
        }
    }

    private fun idOf(name: String): String? =
        if (name.startsWith("cly-") && name.length >= 40) name.substring(4, 40) else null

    @Suppress("DEPRECATION")
    @Synchronized
    private fun resolveNext() {
        if (resolving || closed) return
        val next = resolveQueue.poll() ?: return
        resolving = true
        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(i: NsdServiceInfo, e: Int) { done() }
            override fun onServiceResolved(i: NsdServiceInfo) {
                val id = idOf(i.serviceName)
                val host = i.host
                if (id != null && host != null) {
                    near[id] = InetSocketAddress(host, i.port)
                    onPeersChanged()
                }
                done()
            }
            private fun done() { resolving = false; resolveNext() }
        })
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!closed) {
            val s = try { ss.accept() } catch (e: Exception) { break }
            // Handled one at a time, in arrival order (offer before its ICE candidates).
            runCatching {
                s.use {
                    it.soTimeout = 3000
                    val line = it.getInputStream().bufferedReader().readLine()
                    if (line != null && line.length < 256_000) onEnvelope(JSONObject(line))
                }
            }
        }
    }

    /** Sends if the peer was seen on this network. Returns whether a send was attempted. */
    fun send(toId: String, env: JSONObject): Boolean {
        val addr = near[toId] ?: return false
        if (sender.isShutdown) return false
        sender.execute {
            try {
                Socket().use {
                    it.connect(addr, 3000)
                    it.getOutputStream().apply { write((env.toString() + "\n").toByteArray()); flush() }
                }
            } catch (e: Exception) {
                Log.i(tag, "LAN send to $toId failed: ${e.message}")
            }
        }
        return true
    }

    fun stop() {
        closed = true
        runCatching { regListener?.let { nsd.unregisterService(it) } }
        runCatching { discListener?.let { nsd.stopServiceDiscovery(it) } }
        runCatching { server?.close() }
        runCatching { lock?.release() }
        near.clear()
        exec.shutdownNow()
        sender.shutdownNow()
    }
}
