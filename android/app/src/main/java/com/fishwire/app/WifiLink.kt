package com.fishwire.app

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

object When { fun ms(t0: Long) = System.currentTimeMillis() - t0 }

/** Wi-Fi link: TCP between phones on the same Wi-Fi or hotspot, no internet needed. Frames: 4-byte length + payload;
 *  first frame 0x01 + node name. */
class NetLink(val name: String, private val log: (String) -> Unit = {}) {
    var onPeers: (List<String>) -> Unit = {}
    var onData: (ByteArray, String) -> Unit = { _, _ -> }
    private val server = ServerSocket(0)
    val port: Int get() = server.localPort
    @Volatile private var running = false
    private val t0 = System.currentTimeMillis()

    private class Conn(val s: Socket, @Volatile var name: String?) {
        val out = DataOutputStream(s.getOutputStream().buffered())
    }
    private val conns = CopyOnWriteArrayList<Conn>()
    private val dialing = ConcurrentHashMap<String, Long>()

    val readyNames: List<String> get() = conns.mapNotNull { it.name }.distinct().sorted()

    fun start() {
        running = true
        thread(isDaemon = true, name = "mesh-accept") {
            while (running) {
                try { val s = server.accept(); log("net incoming connection t=${When.ms(t0)} ms"); adopt(s, null) }
                catch (_: Exception) { if (running) Thread.sleep(200) }
            }
        }
        log("net link listening port=$port as $name")
    }

    fun stop() {
        running = false
        try { server.close() } catch (_: Exception) {}
        for (c in conns) try { c.s.close() } catch (_: Exception) {}
        conns.clear(); dialing.clear()
    }

    /** Dial a device found on the network unless there is a connection to it already. Both sides dial; a spare connection is harmless. */
    fun dial(host: InetAddress, port: Int, peer: String) {
        if (!running || peer == name || readyNames.contains(peer)) return
        val now = System.currentTimeMillis()
        dialing[peer]?.let { if (now - it < 4000) return }
        dialing[peer] = now
        thread(isDaemon = true, name = "mesh-dial") {
            try {
                log("net dial to=$peer t=${When.ms(t0)} ms")
                val s = Socket(); s.connect(InetSocketAddress(host, port), 6000)
                adopt(s, peer)
            } catch (e: Exception) { log("net connection failed peer=$peer ${e.javaClass.simpleName} ${e.message}") }
        }
    }

    private fun adopt(s: Socket, peer: String?) {
        s.tcpNoDelay = true
        val c = Conn(s, peer)
        conns.add(c)
        thread(isDaemon = true, name = "mesh-read") {
            try {
                frame(c, byteArrayOf(1) + name.toByteArray())
                log("net connection ready peer=${peer ?: "unnamed yet"} t=${When.ms(t0)} ms")
                if (peer != null) onPeers(readyNames)
                val inp = DataInputStream(s.getInputStream().buffered())
                while (running) {
                    val n = inp.readInt()
                    if (n <= 0 || n >= 1_000_000) break
                    val body = ByteArray(n); inp.readFully(body)
                    if (body[0].toInt() == 1) {
                        c.name = String(body, 1, n - 1)
                        log("net peer named ${c.name} t=${When.ms(t0)} ms")
                        onPeers(readyNames)
                    } else c.name?.let { onData(body, it) }
                }
            } catch (_: Exception) {}
            try { s.close() } catch (_: Exception) {}
            if (conns.remove(c) && running) { log("net connection closed peer=${c.name ?: "?"} t=${When.ms(t0)} ms"); onPeers(readyNames) }
        }
    }

    private fun frame(c: Conn, payload: ByteArray) {
        synchronized(c) { c.out.writeInt(payload.size); c.out.write(payload); c.out.flush() }
    }

    /** Send to every connected device except `except`, on every connection to it. A device that restarted leaves a dead
     *  connection behind that still accepts one write (measured Nov 29 with an iPhone: the question went into the dead
     *  one and was lost), so a spare copy goes on each; the receiver drops a message id it has already seen. */
    fun send(data: ByteArray, except: String? = null) {
        for (c in conns) {
            val n = c.name ?: continue
            if (n == except) continue
            try { frame(c, data) } catch (_: Exception) { try { c.s.close() } catch (_: Exception) {} }
        }
    }
}

/** Finds the other devices: advertises and browses `_hopmesh._tcp` with Android's own DNS-SD (the iPhone's Bonjour sees it). */
class MeshDiscovery(ctx: Context, private val link: NetLink, private val log: (String) -> Unit) {
    private val nsd = ctx.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val lock = (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.createMulticastLock("hop-mesh")
    private val found = ConcurrentHashMap<String, Pair<InetAddress, Int>>()
    private val queue = java.util.concurrent.LinkedBlockingQueue<NsdServiceInfo>()
    @Volatile private var running = false
    @Volatile private var resolving = false

    private val reg = object : NsdManager.RegistrationListener {
        override fun onServiceRegistered(i: NsdServiceInfo) { log("net advertising ${TYPE} as ${i.serviceName}") }
        override fun onRegistrationFailed(i: NsdServiceInfo, e: Int) { log("net advertising FAILED code=$e") }
        override fun onServiceUnregistered(i: NsdServiceInfo) {}
        override fun onUnregistrationFailed(i: NsdServiceInfo, e: Int) {}
    }
    private val disc = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(t: String) { log("net browsing $t") }
        override fun onDiscoveryStopped(t: String) {}
        override fun onStartDiscoveryFailed(t: String, e: Int) { log("net browsing FAILED code=$e") }
        override fun onStopDiscoveryFailed(t: String, e: Int) {}
        override fun onServiceFound(i: NsdServiceInfo) {
            if (i.serviceName == link.name) return
            log("net found service=${i.serviceName}")
            queue.offer(i); next()
        }
        override fun onServiceLost(i: NsdServiceInfo) { found.remove(i.serviceName); log("net lost service=${i.serviceName}") }
    }

    /** Android resolves one service at a time. */
    private fun next() {
        if (resolving) return
        val i = queue.poll() ?: return
        resolving = true
        @Suppress("DEPRECATION")
        nsd.resolveService(i, object : NsdManager.ResolveListener {
            override fun onResolveFailed(s: NsdServiceInfo, e: Int) { log("net resolve failed service=${s.serviceName} code=$e"); resolving = false; next() }
            override fun onServiceResolved(s: NsdServiceInfo) {
                @Suppress("DEPRECATION") val host = s.host
                if (host != null) { found[s.serviceName] = host to s.port; link.dial(host, s.port, s.serviceName) }
                resolving = false; next()
            }
        })
    }

    fun start() {
        running = true
        try { lock?.setReferenceCounted(false); lock?.acquire() } catch (e: Exception) { log("net multicast lock not taken: ${e.message}") }
        val info = NsdServiceInfo().apply { serviceName = link.name; serviceType = TYPE; port = link.port }
        try { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, reg) } catch (e: Exception) { log("net advertising FAILED: ${e.message}") }
        try { nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, disc) } catch (e: Exception) { log("net browsing FAILED: ${e.message}") }
        // a device that was found but is not connected is dialed again every 3 s
        thread(isDaemon = true, name = "mesh-redial") {
            while (running) { Thread.sleep(3000); for ((n, a) in found) link.dial(a.first, a.second, n) }
        }
    }

    fun stop() {
        running = false
        try { nsd.unregisterService(reg) } catch (_: Exception) {}
        try { nsd.stopServiceDiscovery(disc) } catch (_: Exception) {}
        try { lock?.release() } catch (_: Exception) {}
        found.clear(); queue.clear()
    }

    companion object { const val TYPE = "_hopmesh._tcp" }
}
