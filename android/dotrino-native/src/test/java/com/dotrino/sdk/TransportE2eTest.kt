package com.dotrino.sdk

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * THE PROFILE'S TRANSPORT against a REAL proxy and vault (`test-vectors/e2e-transport.mjs`):
 *
 *   node test-vectors/e2e-transport.mjs /tmp/e2e-transport.json &
 *   DOTRINO_E2E_TRANSPORT=/tmp/e2e-transport.json ./gradlew :dotrino-native:testDebugUnitTest --tests '*TransportE2eTest'
 */
class TransportE2eTest {
    private fun harness(): JsonObject {
        val path = System.getenv("DOTRINO_E2E_TRANSPORT")
        assumeTrue("DOTRINO_E2E_TRANSPORT not set: start test-vectors/e2e-transport.mjs to run this", path != null && File(path).exists())
        return Json.parseToJsonElement(File(path!!).readText()).jsonObject
    }

    private suspend fun client(f: JsonObject, which: String): Pair<VaultClient, ProxyConnection> {
        val p = f[which]!!.jsonObject
        val keys = TestKeys.fromJwk(p["privateJwk"]!!.jsonObject, p["encPrivateJwk"]!!.jsonObject)
        val cert = p["cert"]!!.jsonObject
        val enrolledPub = cert["sub"]!!.jsonPrimitive.content
        val k = object : DeviceKeys by keys { override val publickey = enrolledPub }
        val account = Account(id = which, name = "E2E", vault = f["vault"]!!.jsonPrimitive.content,
            proxy = f["proxyUrl"]!!.jsonPrimitive.content, cert = cert, deviceId = p["deviceId"]!!.jsonPrimitive.content)
        val conn = ProxyConnection(account.proxy)
        conn.connect()
        conn.identify(k)
        return VaultClient(account, k, conn) to conn
    }

    @Test fun aPhoneWithTransportOpensTheDrawerAndMintsTurnAndMailbox() = runBlocking {
        val f = harness()
        val (vc, conn) = client(f, "transport")
        try {
            // The paper predates the permission: the first answer is `scope`, renewed once, then served.
            val vars = vc.transportVars()
            val want = f["vars"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }
            assertEquals(want, vars)

            val src = ProfileTransport.VaultSource(vc, who = f["transport"]!!.jsonObject["deviceId"]!!.jsonPrimitive.content)
            assertEquals(true to true, src.status())
            val ice = src.ice()
            assertEquals(listOf("turn:t.example.com:3478", "turns:t.example.com:5349"), ice.iceServers.single().urls)
            assertTrue(ice.iceServers.single().username!!, Regex("^\\d+:[A-Za-z0-9_-]+$").matches(ice.iceServers.single().username!!))
            val box = src.mailbox()
            assertTrue(box.put, box.put.startsWith("https://s3.us-east-1.amazonaws.com/my-box/dotrino/"))
        } finally { conn.close() }
    }

    @Test fun aPhoneWithoutTransportIsToldSo() = runBlocking {
        val f = harness()
        val (vc, conn) = client(f, "noTransport")
        try {
            vc.transportVars()
            fail("a phone without the permission got the drawer")
        } catch (e: VaultError) {
            assertEquals("no-transport-permission", e.code)
        } finally { conn.close() }
    }
}
