package com.dotrino.sdk

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The same vectors as `dotrino-proxy-client/test/profile-transport.test.mjs` (SigV4 from botocore 1.40). */
class ProfileTransportTest {
    private val now = 1796569200000L // 2026-12-06T15:00:00Z
    private val s3 = mapOf("MAILBOX_BUCKET" to "my-box", "MAILBOX_ACCESS_KEY_ID" to "AKIDEXAMPLE", "MAILBOX_SECRET_ACCESS_KEY" to "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY")
    private fun sig(u: String) = Regex("X-Amz-Signature=([0-9a-f]+)").find(u)!!.groupValues[1]

    private inline fun code(expected: String, block: () -> Unit) {
        try { block(); fail("expected $expected") } catch (e: Exception) { assertEquals(expected, ProfileTransport.codeOf(e)) }
    }

    @Test fun statusWithoutValues() {
        assertEquals(false to false, ProfileTransport.status(emptyMap()))
        assertEquals(true to true, ProfileTransport.status(mapOf("TURN_PROVIDER" to "coturn", "TURN_URLS" to "turn:x", "TURN_SECRET" to "s") + s3))
    }

    @Test fun halfAConfigurationIsAnError() {
        code("transport-incomplete") { ProfileTransport.turnProvider(mapOf("TURN_PROVIDER" to "cloudflare", "TURN_KEY_ID" to "k")) }
        code("transport-unknown-provider") { ProfileTransport.turnProvider(mapOf("TURN_PROVIDER" to "twilio")) }
        code("transport-incomplete") { ProfileTransport.mailboxConfig(mapOf("MAILBOX_BUCKET" to "b")) }
        code("transport-incomplete") { ProfileTransport.mailboxConfig(s3 + ("MAILBOX_TTL_HOURS" to "200")) }
    }

    @Test fun coturnCredential() = runBlocking {
        val r = ProfileTransport.iceServersFrom(mapOf("TURN_PROVIDER" to "coturn", "TURN_URLS" to "turn:t.example.com:3478, turns:t.example.com:5349", "TURN_SECRET" to "s3cret"),
            who = "ABCD-1234", ttl = 0, now = now)
        assertEquals(listOf(DirectTransport.IceServer(listOf("turn:t.example.com:3478", "turns:t.example.com:5349"), "1796569200:ABCD-1234", "yE+g2Rzq9+fWzmmdKkv6Vk6W7iM=")), r.iceServers)
        assertEquals(now, r.expires)
    }

    @Test fun cloudflareAsksGenerateIceServers() = runBlocking {
        var asked: Triple<String, Map<String, String>, String>? = null
        val http = ProfileTransport.Http { _, url, headers, body ->
            asked = Triple(url, headers, String(body!!))
            200 to """{"iceServers":[{"urls":["turn:turn.cloudflare.com:3478"],"username":"u","credential":"c"}]}""".toByteArray()
        }
        val r = ProfileTransport.iceServersFrom(mapOf("TURN_PROVIDER" to "cloudflare", "TURN_KEY_ID" to "kid", "TURN_KEY_API_TOKEN" to "tok"), now = now, http = http)
        assertEquals("https://rtc.live.cloudflare.com/v1/turn/keys/kid/credentials/generate-ice-servers", asked!!.first)
        assertEquals("Bearer tok", asked!!.second["Authorization"])
        assertEquals(600, Json.parseToJsonElement(asked!!.third).jsonObject["ttl"]!!.jsonPrimitive.int)
        assertEquals("c", r.iceServers[0].credential)
        assertEquals(now + 600_000, r.expires)
        code("turn-provider-error") { runBlocking { ProfileTransport.iceServersFrom(mapOf("TURN_PROVIDER" to "cloudflare", "TURN_KEY_ID" to "k", "TURN_KEY_API_TOKEN" to "t"), http = { _, _, _, _ -> 401 to ByteArray(0) }) } }
    }

    @Test fun noTurnNoMailboxSaySo() {
        code("no-turn") { runBlocking { ProfileTransport.iceServersFrom(emptyMap()) } }
        code("no-mailbox") { ProfileTransport.mailboxUrlsFrom(emptyMap()) }
    }

    @Test fun sigv4MatchesBotocoreAws() {
        val r = ProfileTransport.mailboxUrlsFrom(s3, now = now, key = "dotrino/abc")
        assertTrue(r.put, r.put.startsWith("https://s3.us-east-1.amazonaws.com/my-box/dotrino/abc?"))
        assertEquals("b2169e1005240d74d23357acbed413204f00423ee0a3b0a3e6e5be20a942c01c", sig(r.put))
        assertEquals("aa7d4f78659044d15945aaf05ef078251af7d770993592f2be69c70b9897dbd1", sig(r.get))
        assertEquals(now + 24 * 3600 * 1000L, r.expires)
    }

    @Test fun sigv4MatchesBotocoreR2() {
        val r = ProfileTransport.mailboxUrlsFrom(s3 + mapOf("MAILBOX_ENDPOINT" to "https://acc123.r2.cloudflarestorage.com", "MAILBOX_REGION" to "auto"), now = now, key = "dotrino/abc")
        assertTrue(r.get.startsWith("https://acc123.r2.cloudflarestorage.com/my-box/dotrino/abc?"))
        assertEquals("905ff738dcdea5c28d51f0985ca48c01d1b70f2547c461a511f29703931bfc47", sig(r.put))
        assertEquals("4bcf3a86b5ba4a9642f16e8d105afb8756f6120a0c3e53d270c5836a6cd7925d", sig(r.get))
    }

    @Test fun aFreshRandomNamePerObject() {
        val a = ProfileTransport.mailboxUrlsFrom(s3); val b = ProfileTransport.mailboxUrlsFrom(s3)
        assertTrue(Regex("^dotrino/[0-9a-f]{32}$").matches(a.key))
        assertNotEquals(a.key, b.key)
    }
}
