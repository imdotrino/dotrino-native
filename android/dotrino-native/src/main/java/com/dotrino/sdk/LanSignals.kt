package com.dotrino.sdk

import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * WEBRTC SIGNALS OVER THE LOCAL NETWORK, BETWEEN MEMBERS OF THE RECORD (`src/lan/signals.js`,
 * `docs/senales-locales.md`): two devices of the same account find each other on the LAN and pass
 * their WebRTC signals over UDP, without the proxy. Only members of the record; anyone else
 * negotiates through the proxy. The cable is [LanCable].
 *
 * On Android the app must hold a `WifiManager.MulticastLock` (and declare
 * `CHANGE_WIFI_MULTICAST_STATE`) for multicast to arrive: pass it in [acquireMulticast].
 */
class LanSignals(
    private val myPub: String,
    private val keys: DeviceKeys,
    /** The members of the record: identity key and encryption key. */
    private val members: suspend () -> List<Member>,
    private val myToken: () -> String?,
    private val app: String? = null,
    private val onSignal: (fromPub: String, fromToken: String?, body: JsonObject) -> Unit,
    private val onPeer: ((pub: String, token: String?, app: String?) -> Unit)? = null,
    private val port: Int = LanCable.SIGNALS_PORT,
    private val group: String = LanCable.GROUP,
    /** Holds the multicast lock while this runs (Android); returns its release. */
    private val acquireMulticast: (() -> (() -> Unit))? = null,
) {
    data class Member(val pub: String, val encPub: String)

    private class Peer(val pub: String, val keys: LanCable.Pair) {
        @Volatile var addr: InetAddress? = null
        @Volatile var port: Int = 0
        @Volatile var token: String? = null
        @Volatile var app: String? = null
        @Volatile var seen: Long = 0
        val replay = LanCable.Replay()
        val parts = ConcurrentHashMap<Long, Pair<Long, Array<String?>>>()
    }

    companion object {
        const val HI_EVERY_MS = 30_000L
        const val FORGET_MS = 90_000L
        private const val PIECE = 1000
        private const val MAX_PIECES = 64
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val peers = ConcurrentHashMap<String, Peer>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val keyLock = Mutex()
    private var sock: MulticastSocket? = null
    /** Everything goes out of this one (see [start]). */
    private var usock: MulticastSocket? = null
    private val packetLock = Mutex()
    private var release: (() -> Unit)? = null
    private var n = System.currentTimeMillis() * 1000
    @Synchronized private fun next() = ++n
    val stats = TrafficCounters()

    class TrafficCounters { @Volatile var sent = 0; @Volatile var received = 0; @Volatile var dropped = 0 }

    private fun interfaces(): List<NetworkInterface> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { i ->
            i.isUp && !i.isLoopback && i.supportsMulticast() && i.inetAddresses.toList().any { it is java.net.Inet4Address }
        }
    }.getOrDefault(emptyList())

    /** Joins the group, listens and starts saying `hi`. Throws when this network has no UDP. */
    fun start() {
        release = acquireMulticast?.invoke()
        val s = MulticastSocket(null as java.net.SocketAddress?).apply {
            reuseAddress = true
            bind(InetSocketAddress(this@LanSignals.port))
            timeToLive = 1
            runCatching { loopbackMode = false }
        }
        val g = InetSocketAddress(InetAddress.getByName(group), port)
        val ifs = interfaces()
        if (ifs.isEmpty()) runCatching { s.joinGroup(g, null) } else ifs.forEach { runCatching { s.joinGroup(g, it) } }
        sock = s
        // EVERYTHING GOES OUT OF A PORT OF ITS OWN (proxy-client 0.61.2): every process of this
        // machine listens on the group's port, and unicast to it reaches only one of them. Replies
        // go to the source port, so leaving from this one they come back here and nowhere else.
        val u = MulticastSocket(0).apply { timeToLive = 1; runCatching { loopbackMode = false } }
        usock = u
        for (sk in listOf(s, u)) scope.launch {
            val buf = ByteArray(LanCable.MAX_PACKET + 1)
            while (isActive) {
                val p = DatagramPacket(buf, buf.size)
                try { sk.receive(p) } catch (_: Exception) { if (sock == null) break else continue }
                val bytes = buf.copyOf(p.length)
                // One packet at a time, in order: in parallel, a later one finishing first made the
                // earlier one look like a replay (proxy-client 0.60.1).
                packetLock.withLock { runCatching { onPacket(bytes, p.address, p.port) }.onFailure { stats.dropped++ } }
            }
        }
        scope.launch { while (isActive) { runCatching { hi() }; delay(HI_EVERY_MS) } }
    }

    fun stop() {
        val s = sock; sock = null
        val u = usock; usock = null
        scope.cancel()
        runCatching { s?.close() }
        runCatching { u?.close() }
        release?.invoke(); release = null
    }

    /** The members with their pair keys (computed once per member). Who left the record is gone. */
    private suspend fun peerList(): List<Peer> = keyLock.withLock {
        val list = runCatching { members() }.getOrDefault(emptyList())
            .filter { it.pub.isNotEmpty() && it.encPub.isNotEmpty() && !Delegation.samePubkey(it.pub, myPub) }
        for (m in list) if (!peers.containsKey(m.pub)) {
            val secret = keys.agree(Crypto.publicKeyOf(m.encPub))
            peers[m.pub] = Peer(m.pub, LanCable.pairKeys(secret, myPub, m.pub))
        }
        peers.keys.retainAll(list.map { it.pub }.toSet())
        list.mapNotNull { peers[it.pub] }
    }

    private fun send(bytes: ByteArray, addr: InetAddress? = null, port: Int = this.port) {
        val s = usock ?: return
        stats.sent++
        if (addr != null) { runCatching { s.send(DatagramPacket(bytes, bytes.size, addr, port)) }; return }
        val g = InetAddress.getByName(group)
        val ifs = interfaces()
        if (ifs.isEmpty()) runCatching { s.send(DatagramPacket(bytes, bytes.size, g, this.port)) }
        else ifs.forEach { i -> runCatching { s.networkInterface = i; s.send(DatagramPacket(bytes, bytes.size, g, this.port)) } }
    }

    /** `hi` to every member (or, by unicast, to one that just arrived). */
    suspend fun hi(only: String? = null) {
        val list = if (only != null) listOfNotNull(peers[only]) else peerList()
        if (list.isEmpty()) return
        val body = buildJsonObject {
            put("t", "hi"); put("pub", myPub); put("token", myToken()); put("app", app); put("n", next())
        }.toString()
        val packet = list.fold(ByteArray(0)) { acc, p -> acc + LanCable.seal(p.keys.send, body) }
        val one = only?.let { peers[it] }
        send(packet, one?.addr, one?.port ?: port)
    }

    private fun alive(p: Peer) = p.addr != null && System.currentTimeMillis() - p.seen < FORGET_MS

    /** Whether the member with that proxy token is on this network now. */
    fun hasToken(token: String): Boolean = peers.values.any { it.token == token && alive(it) }

    /** Sends a signal to a member on this network; false if it is not here. */
    fun sendSignal(token: String, body: JsonObject): Boolean {
        val p = peers.values.firstOrNull { it.token == token && alive(it) } ?: return false
        val text = body.toString()
        val id = next()
        val pieces = maxOf(1, (text.length + PIECE - 1) / PIECE)
        if (pieces > MAX_PIECES) return false
        for (i in 0 until pieces) {
            val msg = buildJsonObject {
                put("t", "sig"); put("to", p.pub); put("n", next()); put("id", id); put("i", i); put("of", pieces)
                put("d", text.substring(i * PIECE, minOf(text.length, (i + 1) * PIECE)))
            }.toString()
            send(LanCable.seal(p.keys.send, msg), p.addr, p.port)
        }
        return true
    }

    private suspend fun onPacket(buf: ByteArray, from: InetAddress, fromPort: Int) {
        if (buf.size > LanCable.MAX_PACKET) return
        val entries = LanCable.unpack(buf)
        if (entries.isEmpty()) return
        val list = peerList()
        for (e in entries) for (p in list) {
            if (!LanCable.isFor(p.keys.recv, e)) continue
            val body = LanCable.open(p.keys.recv, e)?.let { runCatching { json.parseToJsonElement(it) as? JsonObject }.getOrNull() }
            val num = body?.get("n")?.let { runCatching { it.jsonPrimitive.long }.getOrNull() }
            if (body == null || num == null || !p.replay.accept(num)) { stats.dropped++; continue }
            stats.received++
            onBody(p, body, from, fromPort)
            break
        }
    }

    private fun str(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun onBody(p: Peer, body: JsonObject, from: InetAddress, fromPort: Int) {
        when (str(body, "t")) {
            "hi" -> {
                if (!Delegation.samePubkey(str(body, "pub"), p.pub)) return
                val fresh = !alive(p)
                p.addr = from; p.port = fromPort
                p.token = str(body, "token"); p.app = str(body, "app")
                p.seen = System.currentTimeMillis()
                onPeer?.invoke(p.pub, p.token, p.app)
                // The one that just arrived gets an answer now, so it does not wait 30 s to see us.
                if (fresh) scope.launch { runCatching { hi(p.pub) } }
            }
            "sig" -> {
                if (!Delegation.samePubkey(str(body, "to"), myPub)) return
                val of = runCatching { body["of"]!!.jsonPrimitive.int }.getOrNull() ?: return
                val i = runCatching { body["i"]!!.jsonPrimitive.int }.getOrNull() ?: return
                val id = runCatching { body["id"]!!.jsonPrimitive.long }.getOrNull() ?: return
                val d = str(body, "d") ?: return
                if (of !in 1..MAX_PIECES || i !in 0 until of) return
                val now = System.currentTimeMillis()
                p.parts.entries.removeIf { now - it.value.first > 30_000 }
                val acc = p.parts.getOrPut(id) { now to arrayOfNulls(of) }.second
                if (acc.size != of) return
                acc[i] = d
                if (acc.any { it == null }) return
                p.parts.remove(id)
                val parsed = runCatching { json.parseToJsonElement(acc.joinToString("")) as? JsonObject }.getOrNull() ?: return
                onSignal(p.pub, p.token, parsed)
            }
        }
    }
}
