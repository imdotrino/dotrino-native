package com.dotrino.sdk

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.TimeUnit
import javax.crypto.KeyAgreement

/**
 * THIS phone and the JS pilar, members of the same record on a real UDP network: they find each
 * other and pass WebRTC signals both ways without the proxy. The other end is
 * `test-vectors/lan-interop.mjs` (needs `node` and the sibling `dotrino-proxy-client`).
 */
class LanInteropTest {
    private class Soft : DeviceKeys {
        private val enc = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        override val publickey = """{"kty":"EC","crv":"P-256","x":"NATIVE","y":"NATIVE"}"""
        override val encPub = Crypto.jwkOf(enc.public as ECPublicKey)
        override suspend fun sign(text: String) = ""
        override suspend fun agree(peer: PublicKey): ByteArray =
            KeyAgreement.getInstance("ECDH").run { init(enc.private); doPhase(peer, true); generateSecret() }
    }

    @Test fun nativeAndJsMembersNegotiateOverTheLocalNetwork() = runBlocking<Unit> {
        val script = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "test-vectors/lan-interop.mjs") }.firstOrNull { it.exists() }
        val pc = script?.let { File(it.parentFile, "../../dotrino-proxy-client/src/lan/signals.js") }
        assumeTrue("needs node and the sibling proxy-client", script != null && pc!!.exists() && runCatching { ProcessBuilder("node", "-v").start().waitFor() == 0 }.getOrDefault(false))
        val port = 47000 + (Math.random() * 600).toInt()
        val node = ProcessBuilder("node", script!!.path, port.toString()).redirectErrorStream(true).start()
        try {
            val out = node.inputStream.bufferedReader()
            val js = Json.parseToJsonElement(out.readLine()).jsonObject
            val me = Soft()
            node.outputStream.bufferedWriter().apply { write("""{"pub":${JsonPrimitive(me.publickey)},"encPub":${JsonPrimitive(me.encPub)}}""" + "\n"); flush() }
            val record = listOf(LanSignals.Member(me.publickey, me.encPub), LanSignals.Member(js["pub"]!!.jsonPrimitive.content, js["encPub"]!!.jsonPrimitive.content))
            lateinit var lan: LanSignals
            lan = LanSignals(me.publickey, me, { record }, { "TOK-NATIVE" }, port = port, onSignal = { _, token, body ->
                if (body["ping"]?.jsonPrimitive?.content == "ping ñ") lan.sendSignal(token!!, buildJsonObject { put("t", "__rtc"); put("reply", "pong ñ") })
            })
            lan.start()
            try {
                assertEquals(true, node.waitFor(20, TimeUnit.SECONDS))
                assertEquals("OK", out.readLine())
            } finally { lan.stop() }
        } finally { node.destroy() }
    }
}
