package com.dotrino.sdk

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * WHAT RINGS AND WHAT DOES NOT, as it leaves [SealedSession]: acks, accepting a contact and the
 * parts resent on ask go quiet, also when the recipient is gone and the message falls to the queue.
 */
class SealedSessionRingTest {
    /** A message as the proxy gets it. */
    private class Sent(val header: JsonObject, val body: ByteArray) {
        val byKey get() = "to_publickey" in header
        val quiet get() = header["quiet"]?.jsonPrimitive?.content == "true"
        val ring get() = header["ring"] as? JsonObject
    }

    /** Just enough of a proxy: one WebSocket, answers what is asked, says which tokens are gone. */
    private class FakeProxy : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        private var socket: Socket? = null
        val url = "ws://127.0.0.1:${server.localPort}"
        val dead: MutableSet<String> = ConcurrentHashMap.newKeySet<String>()
        private val sent = LinkedBlockingQueue<Sent>()

        init { thread(isDaemon = true) { runCatching { serve() } } }

        private fun serve() {
            val s = server.accept().also { socket = it }
            val input = DataInputStream(BufferedInputStream(s.getInputStream()))
            var key = ""
            while (true) {
                val line = line(input)
                if (line.isEmpty()) break
                if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) key = line.substringAfter(':').trim()
            }
            val accept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
            s.getOutputStream().write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray())
            text(buildJsonObject { put("type", "connected"); put("instance", "tok-me"); put("caps", buildJsonArray { add(JsonPrimitive("encpub")) }) })
            val whole = ByteArrayOutputStream()
            var opcode = 0
            while (true) {
                val b0 = input.readUnsignedByte(); val b1 = input.readUnsignedByte()
                var len = (b1 and 0x7f).toLong()
                if (len == 126L) len = input.readUnsignedShort().toLong() else if (len == 127L) len = input.readLong()
                val mask = ByteArray(4).also { if (b1 and 0x80 != 0) input.readFully(it) }
                val data = ByteArray(len.toInt()).also { input.readFully(it) }
                for (i in data.indices) data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
                val op = b0 and 0x0f
                if (op == 8) return
                if (op > 8) continue   // ping/pong: the client does not send them here
                if (op != 0) opcode = op
                whole.write(data)
                if (b0 and 0x80 == 0) continue
                val message = whole.toByteArray().also { whole.reset() }
                if (opcode == 2) BinPack.decodeFrame(message).let { (header, body) -> got(header, body) }
                else {
                    val o = Json.parseToJsonElement(String(message, Charsets.UTF_8)).jsonObject
                    val id = o["id"]
                    if (id != null) text(buildJsonObject { put("type", o.getValue("type")); put("id", id) })
                }
            }
        }

        private fun line(input: DataInputStream): String {
            val out = StringBuilder()
            while (true) {
                val c = input.readUnsignedByte()
                if (c == '\n'.code) return out.toString().trimEnd('\r')
                out.append(c.toChar())
            }
        }

        private fun got(header: JsonObject, body: ByteArray) {
            sent.add(Sent(header, body))
            val failed = (header["to"] as? JsonArray)?.map { it.jsonPrimitive.content }?.filter { it in dead }.orEmpty()
            val id = header["id"] ?: return
            if (failed.isNotEmpty()) text(buildJsonObject {
                put("type", "message_sent"); put("id", id); put("failed", buildJsonArray { failed.forEach { add(JsonPrimitive(it)) } })
            })
        }

        fun next(): Sent = sent.poll(20, TimeUnit.SECONDS) ?: throw AssertionError("nothing else reached the proxy")
        fun nothingMore() = assertNull("something else was sent", sent.poll(500, TimeUnit.MILLISECONDS))

        /** A binary message for the client, from another person. */
        fun deliver(from: String?, fromPubkey: String, body: ByteArray) = write(2, BinPack.encodeFrame(buildJsonObject {
            put("type", "message"); if (from != null) put("from", from); put("from_publickey", fromPubkey)
        }, body))

        private fun text(o: JsonObject) = write(1, o.toString().toByteArray(Charsets.UTF_8))

        @Synchronized private fun write(opcode: Int, data: ByteArray) {
            val out = ByteArrayOutputStream()
            out.write(0x80 or opcode)
            when {
                data.size < 126 -> out.write(data.size)
                data.size < 65536 -> { out.write(126); out.write(data.size shr 8); out.write(data.size and 0xff) }
                else -> { out.write(127); for (i in 7 downTo 0) out.write((data.size.toLong() shr (8 * i)).toInt() and 0xff) }
            }
            out.write(data)
            socket!!.getOutputStream().apply { write(out.toByteArray()); flush() }
        }

        override fun close() { runCatching { socket?.close() }; runCatching { server.close() } }
    }

    private val ana = Profile.of(TestKeys.fresh())
    private val beto = Profile.of(TestKeys.fresh())
    private val betoKeys = listOf(beto.encPub)

    private fun msg(type: String, mid: String = "m-1", text: String = "hola") =
        buildJsonObject { put("type", type); put("mid", mid); put("text", text) }

    private fun withSession(block: suspend (FakeProxy, SealedSession) -> Unit) = FakeProxy().use { proxy ->
        val session = SealedSession(listOf(proxy.url), ana, "messenger")
        session.ringMark = { RingMark.of(it) }
        try {
            runBlocking {
                session.start()
                assertTrue("never got online", session.awaitOnline())
                block(proxy, session)
            }
        } finally { session.close() }
    }

    private suspend fun assertRingsFor(s: Sent, mid: String) {
        assertTrue("to the queue", s.byKey)
        assertTrue("rings", !s.quiet)
        assertNotNull("carries its mark", s.ring)
        val (mark, _) = RingMark.open(s.ring.toString(), beto)!!
        assertEquals(RingMark.Kind.MESSAGE, mark.kind)
        assertEquals(mid, mark.message)
    }

    private fun assertSilent(s: Sent) {
        assertTrue("to the queue", s.byKey)
        assertTrue("does not ring", s.quiet)
        assertNull("no mark", s.ring)
    }

    @Test fun byKeyOnlyWhatIsToBeAnnouncedRings() = withSession { proxy, session ->
        session.sendSealed(beto.publickey, msg("DM"), betoKeys)
        assertRingsFor(proxy.next(), "m-1")
        for (type in listOf("DM_ACK", "CONTACT_ACCEPT", "DM_COPY", "DM_READ")) {
            session.sendSealed(beto.publickey, msg(type), betoKeys)
            assertSilent(proxy.next())
        }
        proxy.nothingMore()
    }

    @Test fun theRecipientIsGoneAndItFallsToTheQueue() = withSession { proxy, session ->
        proxy.dead.add("tok-beto")
        for (type in listOf("DM_ACK", "CONTACT_ACCEPT")) {
            session.sendSealedTo("tok-beto", msg(type), betoKeys, beto.publickey)
            assertTrue("first live, by token", !proxy.next().byKey)
            assertSilent(proxy.next())
        }
        session.sendSealedTo("tok-beto", msg("DM", "m-2"), betoKeys, beto.publickey)
        assertTrue(!proxy.next().byKey)
        assertRingsFor(proxy.next(), "m-2")
        proxy.nothingMore()
    }

    @Test fun thePartsAskedForAgainDoNotRing() = withSession { proxy, session ->
        val theirs = IdentitySealing(beto, "messenger")
        session.sendSealed(beto.publickey, msg("DM", "m-big", "x".repeat(900_000)), betoKeys)
        val first = proxy.next()
        val (head, _) = theirs.openBinaryPacked(BinPack.unpack(first.body))
        val (id, n) = MessageParts.headOf(head.json)!!
        assertRingsFor(first, "m-big")
        repeat(n - 1) { assertRingsFor(proxy.next(), "m-big") }

        val ask = theirs.sealBinary(MessageParts.ask(id, listOf(0)), listOf(ana.encPub))
        // Asked from the queue: there is no connection of theirs to answer.
        proxy.deliver(null, beto.publickey, ask)
        assertSilent(proxy.next())

        // Asked live, and gone before the part got there: it falls to the queue, still quiet.
        proxy.dead.add("tok-beto")
        proxy.deliver("tok-beto", beto.publickey, ask)
        assertTrue(!proxy.next().byKey)
        assertSilent(proxy.next())
        proxy.nothingMore()
    }
}
