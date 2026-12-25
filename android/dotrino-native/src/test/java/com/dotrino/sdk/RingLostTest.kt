package com.dotrino.sdk

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.PublicKey
import java.time.Instant
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * THE EATEN NOTICES OF 2026-12-24: the phone wakes, opens a NEW connection, nothing of what rang
 * comes, and the ring said «there was nothing». Each case is one way the message was somewhere else,
 * measured against the real proxy: `identified` says `queued_delivered: 0` in all of them.
 */
class RingLostTest {
    private class Queued(val qid: Long, val body: ByteArray, val at: Long, val fromPubkey: String)

    /** A proxy with a queue: hands it over on identifying, keeps it until acknowledged, takes it back if the connection dies. */
    private class Node : AutoCloseable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val url = "ws://127.0.0.1:${server.localPort}"
        private val queue = mutableListOf<Queued>()
        private val inflight = HashMap<Long, Queued>()
        private val ids = AtomicInteger(1)
        /** Another connection of this phone, dead without the proxy knowing, holds the queue. */
        @Volatile var heldByADeadSocket = false
        /** Runs once the phone is identified, with the way to write to it live. */
        @Volatile var onIdentified: ((live: (ByteArray, String) -> Unit) -> Unit)? = null
        val identified = AtomicInteger(0)
        @Volatile private var current: Socket? = null

        init { thread(isDaemon = true) { runCatching { while (true) { val s = server.accept(); thread(isDaemon = true) { runCatching { serve(s) }; gone(s) } } } } }

        fun waiting() = synchronized(queue) { queue.size + inflight.size }
        fun put(body: ByteArray, fromPubkey: String, at: Long = System.currentTimeMillis()): Long =
            synchronized(queue) { queue.add(Queued(ids.getAndIncrement().toLong(), body, at, fromPubkey)); at }
        /** The dead socket is noticed at last: its queue goes to the connection that is up. */
        fun deadSocketGone() { heldByADeadSocket = false; current?.let { flush(it) } }

        private fun gone(s: Socket) { synchronized(queue) { if (current === s) { current = null; queue.addAll(inflight.values); inflight.clear() } }; runCatching { s.close() } }

        private fun flush(s: Socket) {
            if (heldByADeadSocket) return
            val mine = synchronized(queue) { queue.toList().also { queue.clear(); it.forEach { q -> inflight[q.qid] = q } } }
            for (q in mine) write(s, 2, BinPack.encodeFrame(buildJsonObject {
                put("type", "message"); put("from_publickey", q.fromPubkey); put("queued", true)
                put("queued_at", Instant.ofEpochMilli(q.at).toString()); put("qid", q.qid)
            }, q.body))
        }

        private fun serve(s: Socket) {
            val input = DataInputStream(BufferedInputStream(s.getInputStream()))
            var key = ""
            while (true) {
                val line = line(input)
                if (line.isEmpty()) break
                if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) key = line.substringAfter(':').trim()
            }
            val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
            s.getOutputStream().write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
            text(s, buildJsonObject { put("type", "connected"); put("instance", "tok-${ids.getAndIncrement()}"); put("caps", buildJsonArray { add(JsonPrimitive("encpub")) }) })
            val whole = ByteArrayOutputStream(); var opcode = 0
            while (true) {
                val b0 = input.readUnsignedByte(); val b1 = input.readUnsignedByte()
                var len = (b1 and 0x7f).toLong()
                if (len == 126L) len = input.readUnsignedShort().toLong() else if (len == 127L) len = input.readLong()
                val mask = ByteArray(4).also { if (b1 and 0x80 != 0) input.readFully(it) }
                val data = ByteArray(len.toInt()).also { input.readFully(it) }
                for (i in data.indices) data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
                val op = b0 and 0x0f
                if (op == 8) return
                if (op > 8) continue
                if (op != 0) opcode = op
                whole.write(data)
                if (b0 and 0x80 == 0) continue
                val message = whole.toByteArray().also { whole.reset() }
                if (opcode != 1) continue
                val o = Json.parseToJsonElement(String(message, Charsets.UTF_8)).jsonObject
                when (o["type"]?.jsonPrimitive?.content) {
                    "queue-ack" -> synchronized(queue) { (o["ids"] as JsonArray).forEach { inflight.remove(it.jsonPrimitive.long) } }
                    "identify" -> {
                        current = s; flush(s)
                        text(s, buildJsonObject { put("type", "identified"); put("id", o.getValue("id")) })
                        identified.incrementAndGet()
                        onIdentified?.let { f -> thread(isDaemon = true) { runCatching { f { body, from -> live(s, body, from) } } } }
                    }
                    else -> o["id"]?.let { id -> text(s, buildJsonObject { put("type", o.getValue("type")); put("id", id) }) }
                }
            }
        }
        private fun live(s: Socket, body: ByteArray, from: String) = write(s, 2, BinPack.encodeFrame(buildJsonObject { put("type", "message"); put("from", "tok-ana"); put("from_publickey", from) }, body))
        fun live(body: ByteArray, from: String) = live(current!!, body, from)

        private fun line(input: DataInputStream): String {
            val out = StringBuilder()
            while (true) { val c = input.readUnsignedByte(); if (c == '\n'.code) return out.toString().trimEnd('\r'); out.append(c.toChar()) }
        }
        private fun text(s: Socket, o: JsonObject) = write(s, 1, o.toString().toByteArray(Charsets.UTF_8))
        private fun write(s: Socket, opcode: Int, data: ByteArray) = synchronized(s) {
            val out = ByteArrayOutputStream(); out.write(0x80 or opcode)
            if (data.size < 126) out.write(data.size) else { out.write(126); out.write(data.size shr 8); out.write(data.size and 0xff) }
            out.write(data); s.getOutputStream().apply { write(out.toByteArray()); flush() }
        }
        override fun close() { runCatching { server.close() }; runCatching { current?.close() } }
    }

    /** The identity app: another process, that on a phone just woken may not answer in time. */
    private class SlowIdentity(private val k: TestKeys) : DeviceKeys by k {
        @Volatile var failures = 0
        override suspend fun agree(peer: PublicKey): ByteArray {
            if (failures > 0) { failures--; throw IdentityClient.IdentityError("the identity app did not answer deriveBits", "identity-no-reply") }
            return k.agree(peer)
        }
    }

    private val identity = SlowIdentity(TestKeys.fresh())
    private val me = Profile.of(identity)
    private val ana = Profile.of(TestKeys.fresh())
    private suspend fun sealed(type: String) = IdentitySealing(ana, "messenger").sealBinary(buildJsonObject { put("type", type); put("text", "hola") }, listOf(me.encPub))

    /** The phone: a session and an app that announces only the DMs. */
    private inner class Phone(vararg nodes: Node) : AutoCloseable {
        val session = SealedSession(nodes.map { it.url }, me, "messenger")
        val arrivals = Arrivals()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        init {
            session.onMessage { m -> arrivals.track(scope, { true }) { if (m.payload["type"]!!.jsonPrimitive.content == "DM") arrivals.announce() } }
        }
        suspend fun ring(at: Long) = withTimeout(25_000) { RingWait(RingWait.SessionLink(session, arrivals) { true }).await(at) }
        override fun close() { session.close(); scope.cancel() }
    }

    @Test fun theQueueIsInTheOtherProxy() = runBlocking<Unit> {
        // It could not reach its own proxy (no network while asleep) and moved to the other one.
        Node().use { home -> Node().use { other -> Phone(other, home).use { p ->
            val rang = home.put(sealed("DM"), ana.publickey)
            p.session.start()
            assertEquals(RingWait.Result.SHOWN, p.ring(rang))
        } } }
    }

    @Test fun aDeadSocketStillHoldsTheQueue() = runBlocking<Unit> {
        Node().use { node -> Phone(node).use { p ->
            node.heldByADeadSocket = true
            val rang = node.put(sealed("DM"), ana.publickey)
            p.session.start()
            assertEquals("not known: it is tried again", RingWait.Result.UNKNOWN, p.ring(rang))
            // The proxy notices while the second attempt is on.
            p.scope.launch { delay(1_000); node.deadSocketGone() }
            assertEquals(RingWait.Result.SHOWN, p.ring(rang))
        } }
    }

    @Test fun aContactGreetingBackIsNotWhatRang() = runBlocking<Unit> {
        // Delivered live to a dead socket: the proxy no longer has it. The phone greets on connecting
        // and the contact answers: that is not what rang.
        Node().use { node -> Phone(node).use { p ->
            val hello = sealed("HELLO")
            node.onIdentified = { live -> Thread.sleep(300); live(hello, ana.publickey) }
            p.session.start()
            assertEquals(RingWait.Result.UNKNOWN, p.ring(System.currentTimeMillis() - 1_000))
        } }
    }

    @Test fun anAckExplainsItsOwnRingAndNotTheNextOne() = runBlocking<Unit> {
        Node().use { node -> Phone(node).use { p ->
            val rang = node.put(sealed("DM_ACK"), ana.publickey, System.currentTimeMillis() - 3_000)
            p.session.start()
            assertEquals("the ack rang: nothing to say", RingWait.Result.NOTHING, p.ring(rang + 20))
            assertEquals("the same ack, rung by the other proxy too", RingWait.Result.NOTHING, p.ring(rang + 200))
            assertEquals("another message rang", RingWait.Result.UNKNOWN, p.ring(rang + 1_500))
        } }
    }

    @Test fun identityNotAnsweringAtFirstDoesNotLoseTheMessage() = runBlocking<Unit> {
        Node().use { node -> Phone(node).use { p ->
            val rang = node.put(sealed("DM"), ana.publickey)
            p.session.start()
            identity.failures = 1
            assertEquals(RingWait.Result.SHOWN, p.ring(rang))
            delay(500); assertEquals("acknowledged once it is in its chat", 0, node.waiting())
        } }
    }

    @Test fun identityNotAnsweringLeavesTheMessageInTheProxy() = runBlocking<Unit> {
        Node().use { node -> Phone(node).use { p ->
            val rang = node.put(sealed("DM"), ana.publickey)
            identity.failures = 1_000
            p.session.start()
            assertEquals(RingWait.Result.UNKNOWN, p.ring(rang))
            delay(500); assertEquals("not acknowledged: nobody read it", 1, node.waiting())
            identity.failures = 0
            p.session.reconnect()
            assertEquals(RingWait.Result.SHOWN, p.ring(rang))
        } }
    }

    @Test fun whatTheAppCouldNotKeepStaysInTheProxy() = runBlocking<Unit> {
        Node().use { node -> SealedSession(listOf(node.url), me, "messenger").let { s ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default); val arrivals = Arrivals(); val tries = AtomicInteger(0)
            s.onMessage { m -> arrivals.track(scope, { true }, m.ack) { delay(300); if (tries.incrementAndGet() == 1) error("the disk is full") else arrivals.announce() } }
            try {
                node.put(sealed("DM"), ana.publickey)
                s.start(); assertTrue(s.awaitOnline()); delay(800)
                assertEquals("the first try failed", 1, arrivals.failed); assertEquals(1, node.waiting())
                s.reconnect(); delay(2_500)
                assertEquals("handed over again", 1, arrivals.announced); assertEquals(0, node.waiting())
            } finally { s.close(); scope.cancel() }
        } }
    }

    @Test fun aLiveMessageOnAWorkingConnectionNeedsNoOther() = runBlocking<Unit> {
        Node().use { node -> Phone(node).use { p ->
            p.session.start(); assertTrue(p.session.awaitOnline()); delay(6_000)
            node.live(sealed("DM"), ana.publickey); val rang = System.currentTimeMillis(); delay(300)
            assertEquals("already said", RingWait.Result.NOTHING, p.ring(rang))
            assertEquals(1, node.identified.get())
        } }
    }
}
