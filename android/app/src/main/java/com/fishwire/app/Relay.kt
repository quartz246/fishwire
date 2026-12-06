package com.fishwire.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.web3j.abi.datatypes.generated.Bytes32
import org.web3j.utils.Numeric
import java.math.BigInteger
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

@Serializable data class HopSig(val a: String, val s: String)

/** One paid message travelling the mesh. `next` is the hop the current holder chose; everyone else ignores it. */
@Serializable data class Packet(
    val t: String = "msg",
    val id: String,              // 0x + 32 bytes
    val sender: String,
    val recipient: String,
    val fee: String,             // relay fee, wei, decimal
    val amount: String = "0",    // the payment to the receiver, wei, decimal
    val expiry: Long,            // unix seconds
    val body: String,            // the message text (utf-8)
    val senderSig: String,       // voucher signature
    val hops: List<HopSig> = emptyList(),
    val next: String = "",
    val bin: String = "",        // private sends: sealed payload (hex); relays only ever see ciphertext
) {
    fun payload(): ByteArray = if (bin.isNotEmpty()) Numeric.hexStringToByteArray(bin) else body.toByteArray()
    val isPrivate: Boolean get() = bin.isNotEmpty()
}

/** What each phone tells its neighbours every few seconds. dist = hops to a phone with internet (0 = I have data). */
@Serializable data class Ack(val t: String = "ack", val id: String, val by: String, val to: String)

/** A relay with data tells the sender, back over the mesh, that the receiver has signed: the payment arrived. */
@Serializable data class Done(val t: String = "done", val id: String, val to: String)

@Serializable data class Hello(val t: String = "hello", val a: String, val dist: Int, val name: String = "", val sat: Boolean = false)

data class Peer(val addr: String, val dist: Int, val name: String, val seen: Long, val via: String, val sat: Boolean = false)
data class Line(val at: Long, val text: String, val kind: String = "info")   // kind: info | send | hop | chain | pay | warn
data class Outgoing(val p: Packet, var status: String, val at: Long = System.currentTimeMillis(), val secs: Int = -1, val note: String = "")
data class Inbox(val id: String, val from: String, val body: String, var status: String, val hops: Int, val amount: String = "0")

object Relay {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rnd = SecureRandom()
    const val NO_ROUTE = 99

    val peers = ConcurrentHashMap<String, Peer>()            // by address
    private val linkName = ConcurrentHashMap<String, String>() // link peer name -> address (we use the address as name)
    val log = mutableStateListOf<Line>()
    val outbox = mutableStateListOf<Outgoing>()
    val inbox = mutableStateListOf<Inbox>()
    private val holding = ConcurrentHashMap<String, Packet>()  // store-and-forward: packets waiting for a route
    private val seen = ConcurrentHashMap<String, Long>()
    private val handed = ConcurrentHashMap<String, Pair<Packet, Int>>()   // handed to a next hop, not yet confirmed

    var online by mutableStateOf(false)
    var satellite by mutableStateOf(false)   // my internet is a satellite link
    var dataOff by mutableStateOf(false)     // owner switch: "don't use my data" (the phone acts like it has none)
    var shareData by mutableStateOf(true)    // owner switch: carry other people's messages out over my data
    var dist by mutableStateOf(NO_ROUTE)
    var peerCount by mutableStateOf(0)
    var earned by mutableStateOf(BigInteger.ZERO)   // unclaimed relay earnings held by the escrow
    private var earnedKnown = false
    private var started = false
    var nickname = ""

    private var wifi: NetLink? = null
    private var disc: MeshDiscovery? = null
    private var ble: BleLink? = null
    private var bleSrv: BleServer? = null
    private lateinit var app: Context

    fun say(text: String, kind: String = "info") {
        android.util.Log.i("Hop", "[$kind] $text")
        scope.launch(Dispatchers.Main) { log.add(0, Line(System.currentTimeMillis(), text, kind)); if (log.size > 300) log.removeAt(log.size - 1) }
    }

    fun start(ctx: Context) {
        if (started) return
        started = true
        app = ctx.applicationContext
        nickname = android.os.Build.MODEL
        val me = Wallet.address
        val l: (String) -> Unit = { s -> android.util.Log.d("HopLink", s) }
        wifi = NetLink(me, l).also { it.onData = ::received; it.onPeers = { hello() }; it.start() }
        disc = MeshDiscovery(app, wifi!!, l).also { it.start() }
        startBle()
        scope.launch { while (true) { tick(); delay(3000) } }
        scope.launch { while (true) { delay(1000); try { resendUnconfirmed() } catch (_: Exception) {} } }
        scope.launch { while (true) { if (online) try { Chain.poll() } catch (e: Exception) { say("chain read failed: ${e.message}", "warn") }; delay(3000) } }
        scope.launch { while (true) { if (online) try { checkEarned() } catch (_: Exception) {}; delay(4000) } }
        scope.launch { while (true) { if (online) try { for (o in outbox.toList()) if (o.status != "delivered" && o.status != "waiting" && Chain.isSettled(o.p.id)) arrived(o.p.id) } catch (_: Exception) {}; delay(2500) } }
        say("Fishwire is on. Your address ${Wallet.short(me)}")
    }

    /** Relay earnings are credited by the escrow when the receiver signs. Tell the owner when they go up. */
    private fun checkEarned() {
        val e = Chain.earned()
        if (earnedKnown && e > earned) {
            val got = Chain.okb(e - earned)
            say("You earned $got OKB for carrying a payment", "pay")
            RelayService.paid(app, "+$got OKB for carrying a payment")
        }
        if (!earnedKnown || e != earned) RelayService.status(app, if (e.signum() > 0) "Earned ${Chain.okb(e)} OKB so far" else "Earning on every payment you carry")
        earned = e; earnedKnown = true
    }

    fun startBle() {
        if (ble != null || !BleLink.allowed(app)) return
        val me = Wallet.address
        val l: (String) -> Unit = { s -> android.util.Log.d("HopLink", s) }
        ble = BleLink(app, me, l).also { it.onData = ::received; it.onPeers = { hello() }; it.start() }
        bleSrv = BleServer(app, me, l).also { it.onData = ::received; it.onPeers = { hello() }; it.start() }
    }

    private fun hasInternet(): Boolean {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val c = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        // Android 15+: TRANSPORT_SATELLITE (10). A satellite link counts as data: this phone becomes a gateway.
        satellite = android.os.Build.VERSION.SDK_INT >= 35 && c.hasTransport(10)
        return c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) || satellite)
    }

    private fun tick() {
        val now = System.currentTimeMillis()
        peers.entries.removeIf { now - it.value.seen > 12_000 }
        val wasOnline = online
        online = hasInternet() && !dataOff
        if (online && !wasOnline) say("You have data. Payments you hold go out now.", "chain")
        dist = when {
            online && shareData -> 0
            online -> NO_ROUTE
            else -> (peers.values.minOfOrNull { it.dist } ?: NO_ROUTE).let { if (it >= NO_ROUTE - 1) NO_ROUTE else it + 1 }
        }
        peerCount = peers.size
        hello()
        // retry anything waiting for a route (the store-and-forward part)
        for (p in holding.values.toList()) route(p)
    }

    /** Re-send anything the next hop has not confirmed, once a second (a dead link swallows a write without an error). */
    private fun resendUnconfirmed() {
        for ((id, v) in handed.entries.toList()) {
            val (p, n) = v
            if (n >= 45 || !peers.containsKey(p.next)) { handed.remove(id); holding[id] = p.copy(next = ""); continue }
            handed[id] = p to n + 1
            broadcast(json.encodeToString(Packet.serializer(), p).toByteArray())
        }
    }

    fun hello() {
        val h = Hello(a = Wallet.address, dist = dist, name = nickname, sat = online && satellite)
        broadcast(json.encodeToString(Hello.serializer(), h).toByteArray())
    }

    private fun broadcast(b: ByteArray) {
        wifi?.send(b); ble?.send(b); bleSrv?.send(b)
    }

    private fun received(data: ByteArray, from: String) {
        val s = String(data)
        try {
            when {
                s.contains("\"t\":\"hello\"") -> {
                    val h = json.decodeFromString(Hello.serializer(), s)
                    if (h.a == Wallet.address) return
                    val fresh = !peers.containsKey(h.a)
                    peers[h.a] = Peer(h.a, h.dist, h.name, System.currentTimeMillis(), from, h.sat)
                    if (fresh) say("Found ${h.name.ifBlank { Wallet.short(h.a) }} nearby" + if (h.dist == 0) (if (h.sat) " · has data by satellite" else " · has data") else "")
                }
                s.contains("\"t\":\"done\"") -> {
                    val d = json.decodeFromString(Done.serializer(), s)
                    if (d.to == Wallet.address) arrived(d.id)
                }
                s.contains("\"t\":\"ack\"") -> {
                    val a = json.decodeFromString(Ack.serializer(), s)
                    if (a.to != Wallet.address) return
                    val h = handed.remove(a.id) ?: return
                    val who = peers[a.by]?.name?.ifBlank { null } ?: Wallet.short(a.by)
                    say("$who confirmed it has ${Wallet.short(a.id)}", "hop")
                    mark(a.id, "carried by $who")
                    h.let { }
                }
                s.contains("\"t\":\"msg\"") -> {
                    val p = json.decodeFromString(Packet.serializer(), s)
                    if (p.next != Wallet.address) return
                    val from = p.hops.lastOrNull()?.a ?: p.sender
                    broadcast(json.encodeToString(Ack.serializer(), Ack(id = p.id, by = Wallet.address, to = from)).toByteArray())
                    val key = p.id + p.hops.size
                    if (seen.putIfAbsent(key, System.currentTimeMillis()) != null) return
                    carry(p)
                }
            }
        } catch (e: Exception) { say("bad packet: ${e.message}", "warn") }
    }

    /** A packet handed to me: check it, sign my hop, then post it (I have data) or pass it on. */
    private fun carry(p: Packet) {
        if (!Proofs.checkVoucher(p)) { say("Dropped a message: the sender's signature is wrong", "warn"); return }
        if (!Proofs.checkHops(p)) { say("Dropped a message: a relay signature is wrong", "warn"); return }
        if (p.recipient == Wallet.address && !online) { say("A message for you arrived over the mesh. It is paid out when a relay with data posts it.", "hop") }
        val prev = p.hops.lastOrNull()?.a ?: p.sender
        val signed = p.copy(hops = p.hops + HopSig(Wallet.address, Numeric.toHexString(Wallet.sign(Proofs.hopHash(p.id, prev, Wallet.address)))), next = "")
        say("Carrying ${Wallet.short(p.id)} for ${Wallet.short(p.sender)} · hop ${signed.hops.size}", "hop")
        route(signed)
    }

    /** The agent's choice: post it myself if I have data, else hand it to the neighbour closest to data, else hold it. */
    private fun route(p: Packet) {
        // my own payment and I have data: no relay needed, post it myself (no relay fee is charged)
        if (online && p.hops.isEmpty() && p.sender == Wallet.address) {
            holding.remove(p.id)
            scope.launch {
                try {
                    val tx = Chain.post(p)
                    say("Sent on X Layer directly, no relay needed · tx ${Wallet.short(tx)}", "chain")
                    mark(p.id, "on chain, waiting for the receiver")
                } catch (e: Exception) { say("Send failed, holding it: ${e.message}", "warn"); holding[p.id] = p }
            }
            return
        }
        val iAmHolderAndSigned = p.hops.lastOrNull()?.a == Wallet.address
        if (online && shareData && iAmHolderAndSigned) {
            holding.remove(p.id)
            scope.launch {
                try {
                    val tx = Chain.post(p)
                    say("Posted on X Layer · ${p.hops.size} relays will be paid on delivery · tx ${Wallet.short(tx)}", "chain")
                    mark(p.id, "on chain, waiting for receipt")
                } catch (e: Exception) { say("Post failed, holding it: ${e.message}", "warn"); holding[p.id] = p }
            }
            return
        }
        val used = p.hops.map { it.a }.toSet() + p.sender + p.recipient
        val best = peers.values.filter { it.addr !in used && it.dist < NO_ROUTE }.minByOrNull { it.dist }
        if (best == null) {
            mark(p.id, "waiting")
            if (holding.putIfAbsent(p.id, p) == null) say("No route to data yet. Holding the payment and passing it to the next phone that comes near.", "hop")
            return
        }
        holding.remove(p.id)
        val out = p.copy(next = best.addr)
        handed[p.id] = out to 0
        broadcast(json.encodeToString(Packet.serializer(), out).toByteArray())
        say("Handed to ${best.name.ifBlank { Wallet.short(best.addr) }} (${if (best.dist == 0) "has data" else "${best.dist} hops from data"})", "hop")
        mark(p.id, "handed to ${best.name.ifBlank { Wallet.short(best.addr) }}")
    }

    private fun mark(id: String, status: String) = scope.launch(Dispatchers.Main) {
        val i = outbox.indexOfFirst { it.p.id == id }
        if (i >= 0 && outbox[i].status != "delivered") outbox[i] = outbox[i].copy(status = status)
    }

    /** The receiver signed: show the sender it arrived, and how long it took. */
    fun arrived(id: String) = scope.launch(Dispatchers.Main) {
        val i = outbox.indexOfFirst { it.p.id == id }
        if (i >= 0 && outbox[i].status != "delivered") {
            val o = outbox[i]
            outbox[i] = o.copy(status = "delivered", secs = ((System.currentTimeMillis() - o.at + 500) / 1000).toInt())
            say("Delivered: ${Chain.okb(BigInteger(o.p.amount))} OKB arrived", "pay")
        }
    }

    /** Owner pays someone. The signed voucher lets any relay post it later; amount and relay fee come out of the prepaid balance. */
    fun send(recipient: String, body: String, amountWei: BigInteger, feeWei: BigInteger) {
        val idb = ByteArray(32).also { rnd.nextBytes(it) }
        val id = Numeric.toHexString(idb)
        val expiry = System.currentTimeMillis() / 1000 + 24 * 3600
        val private = Privacy.isPrivateAddress(recipient)
        val sealed = if (private) Privacy.seal(recipient, body) else null
        val r = sealed?.oneTimeAddress ?: recipient.trim().lowercase()
        val draft = Packet(id = id, sender = Wallet.address, recipient = r, fee = feeWei.toString(), amount = amountWei.toString(), expiry = expiry,
            body = if (private) "" else body, senderSig = "", bin = sealed?.let { Numeric.toHexString(it.payload) } ?: "")
        val v = Proofs.voucherHash(id, Wallet.address, r, amountWei, feeWei, expiry, draft.payload())
        val p = draft.copy(senderSig = Numeric.toHexString(Wallet.sign(v)))
        if (private) say("Private payment: one-time address ${Wallet.short(r)}, note encrypted. Relays can't see who you pay or what you wrote.", "send")
        scope.launch(Dispatchers.Main) { outbox.add(0, Outgoing(p, "waiting", note = body)) }
        say("You paid ${Chain.okb(amountWei)} OKB to ${Wallet.short(r)} · relay fee ${Chain.okb(feeWei)} OKB · nothing is charged unless it arrives", "send")
        route(p)
    }

    /** Called by Chain when a Posted event names me (or one of my one-time addresses) as the receiver. */
    fun delivered(id: String, from: String, body: String, hops: Int, amount: BigInteger, oneTime: org.web3j.crypto.ECKeyPair? = null) = scope.launch(Dispatchers.Main) {
        if (inbox.any { it.id == id }) return@launch
        inbox.add(0, Inbox(id, from, if (oneTime != null) "🔒 $body" else body, "signing receipt", hops, amount.toString()))
        val note = if (body.isBlank()) "" else " · \"$body\""
        say("${if (oneTime != null) "Private payment" else "Payment"} of ${Chain.okb(amount)} OKB from ${Wallet.short(from)}$note · came through $hops relay${if (hops == 1) "" else "s"}", "pay")
        scope.launch {
            try {
                val tx = Chain.settle(id, oneTime)
                say("Receipt signed · ${Chain.okb(amount)} OKB is yours${if (oneTime != null) " (at your one-time address)" else ""} · relays paid · tx ${Wallet.short(tx)}", "pay")
                setInbox(id, "received · relays paid")
            } catch (e: Exception) { say("Receipt failed: ${e.message}", "warn") }
        }
    }

    private fun setInbox(id: String, s: String) = scope.launch(Dispatchers.Main) {
        val i = inbox.indexOfFirst { it.id == id }; if (i >= 0) inbox[i] = inbox[i].copy(status = s)
    }

    /** Hop Sky: re-issue a held message of mine with a sky id (msgId = keccak("hop-sky" ‖ sender ‖ nonce)) and beam it. */
    fun beamSky(ctx: Context, p: Packet) {
        if (p.sender != Wallet.address || SkyLink.sending) return
        val nonce = (rnd.nextInt().toLong() and 0xFFFFFFFFL)
        val id = SkyLink.skyId(p.sender, nonce)
        val v = Proofs.voucherHash(id, p.sender, p.recipient, BigInteger(p.amount), BigInteger(p.fee), p.expiry, p.payload())
        val sky = p.copy(id = id, hops = emptyList(), next = "", senderSig = Numeric.toHexString(Wallet.sign(v)))
        holding.remove(p.id)
        say("Sky beam: ${SkyLink.pack(sky, nonce).size}-byte packet, ${SkyLink.symbols(SkyLink.pack(sky, nonce)).size} symbols", "hop")
        SkyLink.beam(ctx, sky, nonce) { say(it, "hop") }
    }

    /** Packets I am holding with no route: the owner can push them out through a Bluetooth satellite messenger. */
    fun held(): List<Packet> = holding.values.toList()
    fun mine(id: String): Packet? = outbox.firstOrNull { it.p.id == id }?.p

    fun nearbyData(): Int = peers.values.count { it.dist == 0 }
    fun bytes32(h: String) = Bytes32(Numeric.hexStringToByteArray(h))
}
