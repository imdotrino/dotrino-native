package com.dotrino.sdk

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.ECPrivateKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement

/** The local-network cable, against packets sealed by the JS pilar (golden vector `lanWire`). */
class LanCableTest {
    private val v = Json.parseToJsonElement(javaClass.classLoader!!.getResource("vectors.json")!!.readText()).jsonObject["lanWire"]!!.jsonObject
    private val window = v["window"]!!.jsonPrimitive.long
    private val now = window * LanCable.WINDOW_MS + 1234
    private fun b64(s: String) = Base64.getDecoder().decode(s)
    private fun obj(k: String) = v[k]!!.jsonObject
    private fun JsonObject.str(k: String) = this[k]!!.jsonPrimitive.content

    private fun pubJwk(jwk: JsonObject) = """{"kty":"EC","crv":"P-256","x":"${jwk.str("x")}","y":"${jwk.str("y")}"}"""
    private fun agree(myJwk: JsonObject, theirEncPub: String): ByteArray {
        val d = BigInteger(1, Base64.getUrlDecoder().decode(myJwk.str("d")))
        val params = (Crypto.publicKeyOf(pubJwk(myJwk)) as ECPublicKey).params
        val priv = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(d, params))
        return KeyAgreement.getInstance("ECDH").run { init(priv); doPhase(Crypto.publicKeyOf(theirEncPub), true); generateSecret() }
    }

    @Test fun constantsMatchThePilar() {
        assertEquals(v["group"]!!.jsonPrimitive.content, LanCable.GROUP)
        assertEquals(v["sigPort"]!!.jsonPrimitive.content.toInt(), LanCable.SIGNALS_PORT)
        assertEquals(v["invitePort"]!!.jsonPrimitive.content.toInt(), LanCable.INVITE_PORT)
        assertEquals(v["windowMs"]!!.jsonPrimitive.long, LanCable.WINDOW_MS)
    }

    @Test fun memberSignalsOpenOnTheOtherSideAndOnlyThere() {
        val s = obj("signals")
        val a = s["a"]!!.jsonObject; val b = s["b"]!!.jsonObject
        // B computes its pair keys with A: what A sends is B's `recv`.
        val atB = LanCable.pairKeys(agree(b["encPrivateJwk"]!!.jsonObject, a.str("encPub")), b.str("pub"), a.str("pub"))
        assertArrayEquals(b64(s.str("tagAB")), LanCable.tagFor(atB.recv.mac, window))
        assertArrayEquals(b64(s.str("tagBA")), LanCable.tagFor(atB.send.mac, window))
        val entries = LanCable.unpack(b64(s.str("packetAB")))
        assertEquals(2, entries.size)
        val bodies = s["bodies"] as JsonArray
        entries.forEachIndexed { i, e ->
            assertTrue(LanCable.isFor(atB.recv, e, now))
            assertEquals(bodies[i].jsonObject, Json.parseToJsonElement(LanCable.open(atB.recv, e)!!).jsonObject)
            // Its own direction does not open it: a device never reads its own multicast echo.
            assertFalse(LanCable.isFor(atB.send, e, now))
            assertNull(LanCable.open(atB.send, e))
        }
        // And what B seals, A (the pilar's side of the pair, computed the same way) opens.
        val atA = LanCable.pairKeys(agree(a["encPrivateJwk"]!!.jsonObject, b.str("encPub")), a.str("pub"), b.str("pub"))
        val back = LanCable.unpack(LanCable.seal(atB.send, """{"t":"hi","n":1}""", now)).single()
        assertTrue(LanCable.isFor(atA.recv, back, now))
        assertEquals("""{"t":"hi","n":1}""", LanCable.open(atA.recv, back))
    }

    @Test fun invitationChannelMatchesThePilar() {
        val inv = obj("invite")
        val (host, guest) = LanCable.inviteKeys(inv.str("sn"))
        assertArrayEquals(b64(inv.str("tagHost")), LanCable.tagFor(host.mac, window))
        assertArrayEquals(b64(inv.str("tagGuest")), LanCable.tagFor(guest.mac, window))
        val e = LanCable.unpack(b64(inv.str("packetFromGuest"))).single()
        assertTrue(LanCable.isFor(guest, e, now))
        assertEquals(inv["body"]!!.jsonObject, Json.parseToJsonElement(LanCable.open(guest, e)!!).jsonObject)
        assertNull("another invitation sees noise", LanCable.open(LanCable.inviteKeys("otra").second, e))
    }

    @Test fun replayWindowAcceptsReorderedButNotRepeated() {
        val r = LanCable.Replay(window = 8)
        assertTrue(r.accept(10)); assertTrue(r.accept(12)); assertTrue(r.accept(11))
        assertFalse(r.accept(11)); assertFalse(r.accept(12))
        assertTrue(r.accept(30)); assertFalse("too old", r.accept(20))
    }
}
