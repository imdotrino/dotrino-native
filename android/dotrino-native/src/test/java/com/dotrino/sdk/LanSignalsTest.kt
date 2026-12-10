package com.dotrino.sdk

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.KeyAgreement

/**
 * Two members of the record on a real UDP multicast (this machine's network): they find each
 * other, a big signal goes in pieces, and a stranger (not in the record) sees no one.
 */
class LanSignalsTest {
    private class Soft(name: String) : DeviceKeys {
        private val enc = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        override val publickey = """{"kty":"EC","crv":"P-256","x":"$name","y":"$name"}"""
        override val encPub = Crypto.jwkOf(enc.public as ECPublicKey)
        override suspend fun sign(text: String) = ""
        override suspend fun agree(peer: PublicKey): ByteArray =
            KeyAgreement.getInstance("ECDH").run { init(enc.private); doPhase(peer, true); generateSecret() }
    }

    private fun waitFor(ms: Long = 5000, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!ok()) { if (System.currentTimeMillis() > end) throw AssertionError("timed out"); Thread.sleep(20) }
    }

    /** The acta gives the LAN members: only devices with an encryption key; with no acta, none (useLanSignals stays off). */
    @Test fun profileGivesTheActaDevicesWithAnEncryptionKey() {
        val a = Soft("A"); val b = Soft("B")
        val acta = kotlinx.serialization.json.Json.parseToJsonElement("""{"members":[
            {"pub":${kotlinx.serialization.json.JsonPrimitive(a.publickey)},"encPub":${kotlinx.serialization.json.JsonPrimitive(a.encPub)}},
            {"pub":${kotlinx.serialization.json.JsonPrimitive(b.publickey)},"encPub":${kotlinx.serialization.json.JsonPrimitive(b.encPub)}},
            {"pub":"C","encPub":null}]}""") as JsonObject
        assertEquals(listOf(LanSignals.Member(a.publickey, a.encPub), LanSignals.Member(b.publickey, b.encPub)), Profile.of(a, acta).lanMembers)
        assertTrue(Profile.of(a).lanMembers.isEmpty())
        assertFalse(SealedSession(listOf("wss://127.0.0.1:1"), Profile.of(a), "test").useLanSignals())
    }

    @Test fun membersFindEachOtherAndPassABigSignalAStrangerSeesNothing() = runBlocking<Unit> {
        val port = 47000 + (Math.random() * 600).toInt()
        val a = Soft("A"); val b = Soft("B"); val x = Soft("X")
        val record = listOf(LanSignals.Member(a.publickey, a.encPub), LanSignals.Member(b.publickey, b.encPub))
        val atB = CopyOnWriteArrayList<JsonObject>()
        val strangerPeers = CopyOnWriteArrayList<String>()
        val la = LanSignals(a.publickey, a, { record }, { "TOK-A" }, onSignal = { _, _, _ -> }, port = port)
        val lb = LanSignals(b.publickey, b, { record }, { "TOK-B" }, onSignal = { _, tok, body -> assertEquals("TOK-A", tok); atB += body }, port = port)
        val lx = LanSignals(x.publickey, x, { listOf(LanSignals.Member(x.publickey, x.encPub), LanSignals.Member(a.publickey, "")) }, { "TOK-X" },
            onSignal = { _, _, _ -> }, onPeer = { pub, _, _ -> strangerPeers += pub }, port = port)
        lx.start(); la.start(); lb.start()
        try {
            waitFor { la.hasToken("TOK-B") && lb.hasToken("TOK-A") }
            val sdp = "v=0 ñ " + "x".repeat(5000)
            assertTrue(la.sendSignal("TOK-B", buildJsonObject { put("t", DirectTransport.RTC_TAG); put("sdp", sdp) }))
            waitFor { atB.size == 1 }
            assertEquals(sdp, (atB[0]["sdp"] as kotlinx.serialization.json.JsonPrimitive).content)
            assertFalse("a stranger is not reachable", la.hasToken("TOK-X"))
            assertTrue("and sees no one", strangerPeers.isEmpty())
        } finally { la.stop(); lb.stop(); lx.stop() }
    }
}
