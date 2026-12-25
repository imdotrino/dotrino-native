package com.dotrino.sdk

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * PRIVATE NOTES DO NOT LEAVE THE PHONE towards other people nor the registry. Only the API of the
 * 0.81.0 is used here, so the file compiles against it: there these tests FAIL on their assertions.
 * The rules, case by case and the same as the web, are in [PrivateNotesTest]. Same cases as
 * `PrivateNotesLeakTests.swift`. Every identity is made up.
 */
class PrivateNotesLeakTest {
    private val note = "NOTA-SECRETA-de-prueba"
    private val otherNote = "NOTA-DE-OTRO-de-prueba"
    private val subject = TestKeys.fresh().publickey

    private fun book(storage: PeerBook.MemoryStorage = PeerBook.MemoryStorage(), keys: TestKeys = TestKeys.fresh(), acta: JsonObject? = null) =
        PeerBook(storage, Profile.of(keys, acta))
    private fun str(o: JsonObject?, k: String) = (o?.get(k) as? JsonPrimitive)?.content

    /** An envelope signed as the 0.81.0 did it: with the note inside what is signed. */
    private suspend fun rated(by: TestKeys, rating: Int, notes: String, issuedAt: Long): JsonObject {
        val e = buildJsonObject { put("subject", subject); put("rating", rating); put("notes", notes); put("ratedBy", by.publickey); put("issuedAt", issuedAt) }
        return JsonObject(e + ("signature" to JsonPrimitive(by.sign(Canonical.stringify(e)))))
    }
    private fun stored(vararg fields: Pair<String, kotlinx.serialization.json.JsonElement>) =
        PeerBook.MemoryStorage(JsonObject(mapOf(subject to JsonObject(mapOf("publickey" to JsonPrimitive(subject), "lastSeen" to JsonPrimitive(1000)) + fields))).toString())

    @Test fun aNewNoteIsNotInWhatOthersGet() = runBlocking {
        val b = book()
        val rec = b.setRating(subject, 4.0, note)
        assertEquals("mine, in my record", note, str(rec, "notes"))
        val (mine, _) = b.ratingsFor(subject)
        assertEquals("", str(mine, "notes"))
        assertFalse(mine.toString().contains(note))
        assertEquals("others accept the signature", 1, book().mergeEndorsements(subject, listOf(mine!!)))
    }

    @Test fun aNoteStoredBeforeStaysHereAndTheRatingIsSignedAgain() = runBlocking {
        val me = TestKeys.fresh()
        val s = stored("rating" to JsonPrimitive(3), "myRating" to rated(me, 3, note, 1000))
        val b = book(s, me)
        val mine = b.ratingsFor(subject).first!!
        assertEquals("", str(mine, "notes"))
        assertEquals("it replaces the one with the note", 1001L, mine["issuedAt"]!!.jsonPrimitive.long)
        assertEquals("the note is not lost", note, str(b.get(subject), "notes"))
        assertEquals(1, book().mergeEndorsements(subject, listOf(mine)))
        // On disk it is out of the envelope too: another app of the phone, not updated yet, reads the same record.
        val onDisk = Json.parseToJsonElement(s.text!!).jsonObject[subject]!!.jsonObject
        assertFalse(onDisk["myRating"].toString().contains(note))
    }

    @Test fun justReadingTheBookCleansItOnDisk() = runBlocking {
        val s = stored("myRating" to rated(TestKeys.fresh(), 3, note, 1000), "endorsements" to JsonArray(listOf(rated(TestKeys.fresh(), 2, otherNote, 1000))))
        book(s).contacts()
        val onDisk = Json.parseToJsonElement(s.text!!).jsonObject[subject]!!.jsonObject
        assertFalse(onDisk["myRating"].toString().contains(note))
        assertFalse(s.text!!.contains(otherNote))
        assertTrue("mine is kept", s.text!!.contains(note))
    }

    @Test fun aDeviceThatMayNotSignGivesNothingUntilOneCan() = runBlocking {
        val me = TestKeys.fresh()
        val s = stored("rating" to JsonPrimitive(3), "myRating" to rated(me, 3, note, 1000))
        val noSign = buildJsonObject {
            put("members", buildJsonArray { add(buildJsonObject { put("pub", me.publickey); put("caps", buildJsonArray { add(JsonPrimitive("read")) }) }) })
        }
        val waiting = book(s, me, noSign)
        assertNull(waiting.ratingsFor(subject).first)
        assertEquals("the note is still there", note, str(waiting.get(subject), "notes"))
        assertEquals("my trust in them still counts", 0.6, Reputation(Profile.of(me, noSign), waiting).trustOf(subject)!!, 1e-9)
        assertEquals("", str(book(s, me).ratingsFor(subject).first, "notes"))
    }

    @Test fun somebodyElsesNoteCountsButIsNotKeptNorPassedOn() = runBlocking {
        val s = PeerBook.MemoryStorage(); val b = book(s); val rater = TestKeys.fresh()
        assertEquals(1, b.mergeEndorsements(subject, listOf(rated(rater, 2, otherNote, 1000))))
        assertFalse(s.text!!.contains(otherNote))
        assertEquals("2", ((b.get(subject)!!["endorsements"] as JsonArray).single() as JsonObject)["rating"].toString())
        assertEquals(emptyList<JsonObject>(), b.ratingsFor(subject).second)
        // Once that person updates and it comes without note, it can be passed on again.
        assertEquals(1, b.mergeEndorsements(subject, listOf(rated(rater, 2, "", 1001))))
        assertEquals(1, b.ratingsFor(subject).second.size)
    }

    @Test fun anotherDeviceNotUpdatedDoesNotBringTheNoteBackIntoTheEnvelope() = runBlocking {
        val b = book(); val old = TestKeys.fresh()
        b.setRating(subject, 4.0, "la de antes")
        val at = System.currentTimeMillis() + 1000
        val theirs = JsonObject(mapOf("publickey" to JsonPrimitive(subject), "lastSeen" to JsonPrimitive(at), "rating" to JsonPrimitive(2),
            "notes" to JsonPrimitive(note), "myRating" to rated(old, 2, note, at)))
        b.mergeFrom(listOf(theirs))
        val mine = b.ratingsFor(subject).first!!
        assertEquals("the newest wins, as always", "2", mine["rating"].toString())
        assertFalse(mine.toString().contains(note))
        assertEquals(note, str(b.get(subject), "notes"))
        // It gives it back again, seen later: the envelope with the note does not win.
        b.mergeFrom(listOf(JsonObject(theirs + ("lastSeen" to JsonPrimitive(at + 5000)))))
        assertEquals(mine, b.ratingsFor(subject).first)
    }

    @Test fun whatGoesUpToTheVaultHasNoEnvelopeWithANote() = runBlocking {
        val me = TestKeys.fresh()
        val b = book(stored("rating" to JsonPrimitive(3), "myRating" to rated(me, 3, note, 1000)), me)
        var up: JsonObject? = null
        PeerBookBackup(Profile.of(me), b).reconcile { method, args ->
            if (method == "importThreads") up = args
            if (method == "getThreadIndexes") buildJsonObject { put("next", JsonNull) } else buildJsonObject { }
        }
        val peer = (((up!!["threads"] as JsonObject)[PeerBookBackup.THREAD] as JsonArray).single() as JsonObject)["peer"] as JsonObject
        assertEquals("my note travels to my devices", note, str(peer, "notes"))
        assertEquals("", str(peer["myRating"] as JsonObject, "notes"))
        assertNotNull(str(peer["myRating"] as JsonObject, "signature"))
    }

    // ---------- the registry ----------

    /** A registry of the test: keeps what it is sent and says yes. */
    private class FakeRegistry : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${server.localPort}"
        val bodies = CopyOnWriteArrayList<String>()
        init {
            thread(isDaemon = true) {
                while (true) {
                    val c = try { server.accept() } catch (_: java.io.IOException) { break }
                    c.use {
                        val input = it.getInputStream()
                        val head = ByteArrayOutputStream()
                        while (!head.toString("ISO-8859-1").endsWith("\r\n\r\n")) { val b = input.read(); if (b < 0) break; head.write(b) }
                        val length = Regex("(?i)content-length: *(\\d+)").find(head.toString("ISO-8859-1"))?.groupValues?.get(1)?.toInt() ?: 0
                        val body = ByteArray(length); var n = 0
                        while (n < length) { val r = input.read(body, n, length - n); if (r < 0) break; n += r }
                        bodies.add(String(body, Charsets.UTF_8))
                        it.getOutputStream().apply { write("HTTP/1.1 200 OK\r\ncontent-length: 2\r\nconnection: close\r\n\r\n{}".toByteArray()); flush() }
                    }
                }
            }
        }
        override fun close() = server.close()
    }

    @Test fun theRegistryNeverGetsTheNote() = runBlocking {
        FakeRegistry().use { registry ->
            val me = Profile.of(TestKeys.fresh()); val b = PeerBook(PeerBook.MemoryStorage(), me)
            Reputation(me, b, registry.url).rate(subject, mapOf("confianza" to 4, "afinidad" to 2), notes = note)
            assertEquals(2, registry.bodies.size)
            for (sent in registry.bodies) {
                assertFalse(sent.contains(note))
                assertNull("not even empty: the registry refuses the field", Json.parseToJsonElement(sent).jsonObject["data"]!!.jsonObject["notes"])
            }
            assertEquals("it stays in my record", note, str(b.get(subject), "notes"))
        }
    }
}
