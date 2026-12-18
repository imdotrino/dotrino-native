package com.dotrino.sdk

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test

/** Big messages in parts, as `@dotrino/proxy-client` (`src/parts.js`) cuts them: the vector is made by the JS pilar. */
class MessagePartsTest {
    private val v = Json.parseToJsonElement(javaClass.classLoader!!.getResource("vectors.json")!!.readText()).jsonObject["parts"]!!.jsonObject
    private val bin = v["bin"]!!.jsonArray.map { BinPack.unpack(Crypto.fromB64(it.jsonPrimitive.content)) }
    private val text = v["text"]!!.jsonArray.map { it.jsonObject }

    @Test fun bytesRejoinInAnyOrder() {
        val parts = MessageParts()
        val order = listOf(2, 0, 3)
        for (i in order) assertNull(parts.add("A", bin[i]))
        val whole = parts.add("A", bin[1]) as JsonObject
        assertEquals("DM", whole["type"]!!.jsonPrimitive.content)
        assertEquals("hola", whole["text"]!!.jsonPrimitive.content)
        val file = whole["file"]!!.jsonObject
        assertEquals("a.mp4", file["name"]!!.jsonPrimitive.content)
        assertEquals(v["binData"]!!.jsonPrimitive.content, file["data"]!!.jsonPrimitive.content)
    }

    @Test fun textRejoins() {
        val parts = MessageParts()
        var whole: Any? = null
        for (p in text) whole = parts.add("A", p)
        assertEquals(v["textMsg"], whole)
    }

    @Test fun partsAreGroupedByWhoSealedThem() {
        val parts = MessageParts()
        for (i in 0 until bin.size - 1) parts.add("A", bin[i])
        // The last part sealed by somebody else does not complete A's message.
        assertNull(parts.add("B", bin.last()))
        assertEquals("DM", (parts.add("A", bin.last()) as JsonObject)["type"]!!.jsonPrimitive.content)
    }

    @Test fun progressSaysHowManyPartsAreIn() {
        val parts = MessageParts()
        val (id, n) = MessageParts.headOf(bin[0].json)!!
        assertEquals(bin.size, n)
        assertNull(parts.progress("A", id))
        parts.add("A", bin[2]); parts.add("A", bin[0])
        assertEquals(2 to n, parts.progress("A", id))
        assertNull("another sender's are apart", parts.progress("B", id))
        for (p in bin) parts.add("A", p)
        assertNull("once whole, nothing is open", parts.progress("A", id))
    }

    @Test fun aRepeatedPartCountsOnce() {
        val parts = MessageParts()
        assertNull(parts.add("A", bin[0]))
        assertNull(parts.add("A", bin[0]))
        assertNull(parts.add("A", bin[1]))
        assertNull(parts.add("A", bin[2]))
    }

    @Test fun aMalformedPartIsSaid() {
        try {
            MessageParts().add("A", Json.parseToJsonElement("""{"__dotrino_part":{"id":"x","i":3,"n":2},"d":"a"}""").jsonObject)
            fail("a part outside its count went through")
        } catch (e: MessageParts.PartError) { assertEquals("bad-part", e.code) }
    }

    @Test fun whatStopsGettingPartsIsAskedForThenExpiresAndIsSaid() {
        var t = 0L
        val parts = MessageParts { t }
        val expired = mutableListOf<Int>()
        val asked = mutableListOf<Pair<List<Int>, Int>>()
        var who = ""
        parts.onExpire = { sender, _, _, missing -> expired.add(missing); who = sender }
        parts.onAsk = { _, _, miss, _, _, asks -> asked.add(miss to asks) }
        parts.add("A", bin[0])
        // Parts stop coming: the missing ones are asked for, MAX_ASKS times.
        repeat(MessageParts.MAX_ASKS) { t += MessageParts.IDLE_MS + 1; parts.tick() }
        assertEquals(listOf(listOf(1, 2, 3) to 1, listOf(1, 2, 3) to 2, listOf(1, 2, 3) to 3), asked)
        assertEquals(emptyList<Int>(), expired)
        // A new part starts the count again.
        parts.add("A", bin[2])
        t += MessageParts.IDLE_MS + 1; parts.tick()
        assertEquals(listOf(1, 3) to 1, asked.last())
        repeat(MessageParts.MAX_ASKS) { t += MessageParts.IDLE_MS + 1; parts.tick() }
        assertEquals(listOf(2), expired)
        assertEquals("the sender comes with it, to say whose message was lost", "A", who)
        // What was dropped does not complete with the rest.
        assertNull(parts.add("A", bin[1]))
    }

    @Test fun anAskIsReadOnlyWhenWellFormed() {
        assertEquals("m" to listOf(2, 0), MessageParts.readAsk(MessageParts.ask("m", listOf(2, 2, 0))))
        assertNull(MessageParts.readAsk(MessageParts.ask("m", emptyList())))
        assertNull(MessageParts.readAsk(MessageParts.ask("m", listOf(-1))))
    }

    @Test fun sentPartsAreKeptForTheirKeysAndGoAfterAnHour() {
        var t = 0L
        val sent = SentParts { t }
        sent.keep("m", listOf(byteArrayOf(1), byteArrayOf(2)), listOf("K"))
        assertEquals(listOf("K"), sent.get("m")!!.keys)
        t += SentParts.KEEP_MS + 1
        assertNull(sent.get("m"))
    }
}
