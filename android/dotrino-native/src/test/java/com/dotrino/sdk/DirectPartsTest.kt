package com.dotrino.sdk

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What goes over the direct channel in sealed parts: each under 64 KiB, and the other side joins them. */
class DirectPartsTest {
    @Test fun aBigMessageGoesInSealedPartsThatJoin() = runBlocking {
        val ana = Profile.of(TestKeys.fresh()); val beto = Profile.of(TestKeys.fresh())
        val body = (0 until 1_100_000).map { 'a' + (it % 26) }.joinToString("")
        val msg = buildJsonObject { put("t", "songbook.share"); put("body", body) }
        val parts = directParts(IdentitySealing(ana, "songbook"), msg, listOf(beto.encPub))
        assertTrue("more than one part", parts.size > 2)
        assertTrue("every part fits the channel", parts.all { it.size < 64 * 1024 })
        val opener = IdentitySealing(beto, "songbook")
        val joiner = MessageParts()
        var whole: kotlinx.serialization.json.JsonElement? = null
        parts.forEachIndexed { i, p ->
            val (inner, sender) = opener.openBinaryPacked(BinPack.unpack(p))
            assertEquals(ana.encPub, sender)
            val r = joiner.add("ana", inner)
            if (i < parts.size - 1) assertNull(r) else whole = r
        }
        assertEquals(msg, whole)
    }

    @Test fun justOverOnePartStillGoesInTwo() = runBlocking {
        val ana = Profile.of(TestKeys.fresh()); val beto = Profile.of(TestKeys.fresh())
        val msg = buildJsonObject { put("x", "b".repeat(SealedSession.DIRECT_PART_BYTES - 10)) }
        assertEquals(2, directParts(IdentitySealing(ana, "songbook"), msg, listOf(beto.encPub)).size)
    }
}
