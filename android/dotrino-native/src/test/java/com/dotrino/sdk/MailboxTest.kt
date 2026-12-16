package com.dotrino.sdk

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MailboxTest {
    private val store = HashMap<String, ByteArray>()
    private val http = ProfileTransport.Http { method, url, _, body ->
        val key = url.substringBefore('?')
        when (method) {
            "PUT" -> { store[key] = body!!; 200 to ByteArray(0) }
            "GET" -> store[key]?.let { 200 to it } ?: (404 to ByteArray(0))
            else -> 405 to ByteArray(0)
        }
    }
    private val source = object : ProfileTransport.Source {
        override suspend fun ice() = throw ProfileTransport.TransportError("no", "no-turn")
        override suspend fun mailbox() = ProfileTransport.MailboxUrls("https://box.example/o1?sig=put", "https://box.example/o1?sig=get", "o1", 99L)
    }

    private fun code(expected: String, block: suspend () -> Unit) = runBlocking {
        try { block(); fail("expected $expected") } catch (e: Mailbox.MailboxError) { assertEquals(expected, e.code) }
    }

    @Test fun theCouldNotDownloadItIsRecognised() {
        // The same shape proxy-client 0.75.0 sends (`MAILBOX_NACK_TAG`).
        val nack = JsonObject(mapOf("t" to JsonPrimitive("__dotrino_mailbox_nack"), "id" to JsonPrimitive("m1"), "rid" to JsonPrimitive("r"), "code" to JsonPrimitive("mailbox-fetch-failed")))
        assertTrue(Mailbox.isNack(nack))
        assertTrue(!Mailbox.isNotice(nack))
        assertTrue(!Mailbox.isNack(JsonObject(mapOf("t" to JsonPrimitive("__dotrino_mailbox_nack")))))
    }

    @Test fun postThenFetchRoundTrips() = runBlocking {
        val bytes = ByteArray(1_000_000) { (it % 251).toByte() }
        val notice = Mailbox.post(source, bytes, "bin", http)
        assertTrue(Mailbox.isNotice(notice))
        assertEquals("https://box.example/o1?sig=get", notice["get"]!!.jsonPrimitive.content)
        assertTrue("the bucket gets it encrypted, not the message", Mailbox.sha256Hex(bytes) != notice["sha256"]!!.jsonPrimitive.content)
        assertEquals(32, java.util.Base64.getDecoder().decode(notice["key"]!!.jsonPrimitive.content).size)
        val (kind, got) = Mailbox.fetch(notice, http)
        assertEquals("bin", kind)
        assertArrayEquals(bytes, got)
    }

    @Test fun theDownloadSaysHowMuchHasCome() = runBlocking {
        val bytes = ByteArray(300_000) { (it % 7).toByte() }
        val notice = Mailbox.post(source, bytes, "bin", http)
        val ticks = mutableListOf<Long>()
        val (_, got) = Mailbox.fetch(notice, http) { ticks.add(it) }
        assertArrayEquals(bytes, got)
        assertEquals(notice["size"]!!.jsonPrimitive.content.toLong(), ticks.last())
    }

    @Test fun aBadNoticeOrContentStops() {
        val bytes = "hola".toByteArray()
        val good = runBlocking { Mailbox.post(source, bytes, "json", http) }
        fun with(k: String, v: JsonPrimitive) = JsonObject(good + (k to v))
        code("mailbox-bad-notice") { Mailbox.fetch(with("get", JsonPrimitive("http://box.example/o1")), http) }
        code("mailbox-bad-notice") { Mailbox.fetch(with("sha256", JsonPrimitive("xyz")), http) }
        code("mailbox-bad-notice") { Mailbox.fetch(with("size", JsonPrimitive(0)), http) }
        code("mailbox-bad-notice") { Mailbox.fetch(with("k", JsonPrimitive("exe")), http) }
        code("mailbox-bad-content") { Mailbox.fetch(with("size", JsonPrimitive(5)), http) }
        code("mailbox-bad-content") { Mailbox.fetch(with("sha256", JsonPrimitive("0".repeat(64))), http) }
        code("mailbox-fetch-failed") { Mailbox.fetch(with("get", JsonPrimitive("https://box.example/none")), http) }
        code("mailbox-bad-notice") { Mailbox.fetch(with("key", JsonPrimitive("short")), http) }
        code("mailbox-bad-content") { Mailbox.fetch(with("key", JsonPrimitive(java.util.Base64.getEncoder().encodeToString(ByteArray(32)))), http) }
        code("mailbox-upload-failed") { Mailbox.post(source, bytes, "bin") { _, _, _, _ -> 403 to ByteArray(0) } }
    }

    @Test fun theNoticeSaysWhichMessageItIs() {
        fun id(v: kotlinx.serialization.json.JsonElement?) = Mailbox.messageId(JsonObject(if (v == null) emptyMap() else mapOf("id" to v)))
        assertEquals("mid-1", id(JsonPrimitive("mid-1")))
        for (bad in listOf(null, JsonPrimitive(""), JsonPrimitive(7), JsonPrimitive("x".repeat(65)))) assertEquals(null, id(bad))
    }

    @Test fun theNoRoadErrorSaysTheSameNetworkWorks() {
        val e = Mailbox.needsDirectOrConfig(900_000, true)
        assertEquals("needs-direct-or-config", e.code)
        assertTrue(e.message!!.contains("works on the same network (direct WebRTC)"))
    }

    @Test fun moreThanOnePartGoesInPartsAndJoinsWhole() = runBlocking {
        var n = 0
        val many = object : ProfileTransport.Source {
            override suspend fun ice() = throw ProfileTransport.TransportError("no", "no-turn")
            override suspend fun mailbox(): ProfileTransport.MailboxUrls { val k = "p${n++}"; return ProfileTransport.MailboxUrls("https://box.example/$k?sig=put", "https://box.example/$k?sig=get", k, 50L + n) }
        }
        val bytes = ByteArray(Mailbox.PART_BYTES * 2 + 5) { (it % 253).toByte() }
        val notice = Mailbox.post(many, bytes, "bin", http)
        val parts = notice["parts"] as kotlinx.serialization.json.JsonArray
        assertEquals(3, parts.size)
        assertEquals(51L, notice["expires"]!!.jsonPrimitive.content.toLong())
        var last = 0L
        val (kind, got) = Mailbox.fetch(notice, http) { last = it }
        assertEquals("bin", kind)
        assertArrayEquals(bytes, got)
        assertEquals(notice["size"]!!.jsonPrimitive.content.toLong(), last)
        val swapped = JsonObject(notice + ("parts" to kotlinx.serialization.json.JsonArray(listOf(parts[1], parts[0], parts[2]))))
        code("mailbox-bad-content") { Mailbox.fetch(swapped, http) }
    }
}
