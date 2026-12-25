package com.dotrino.sdk

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * The private note, case by case, against what the WEB identity answers (`privateNotes` in
 * `vectors.json`, made by `test-vectors/private-notes.mjs`). Same cases as `PrivateNotesTests.swift`.
 */
class PrivateNotesTest {
    private val v = Json.parseToJsonElement(javaClass.classLoader!!.getResource("vectors.json")!!.readText()).jsonObject.getValue("privateNotes").jsonObject
    private val subject = v.getValue("subject").jsonPrimitive.content
    private fun cases(k: String) = v.getValue(k).jsonArray.map { it.jsonObject }
    private fun orNull(e: JsonElement?): JsonElement? = e.takeUnless { it is JsonNull }
    private fun book(storage: PeerBook.MemoryStorage = PeerBook.MemoryStorage()) = PeerBook(storage, Profile.of(TestKeys.fresh()))
    private fun only(o: JsonObject?, vararg keys: String) = o?.let { JsonObject(it.filterKeys { k -> k in keys }) }

    @Test fun theEnvelopeIsCleanedLikeTheWeb() {
        for (c in cases("envelopes")) {
            val env = c.getValue("in").jsonObject
            assertEquals("clean $env", c["clean"], PrivateNotes.withoutNote(env))
            assertEquals("shareable $env", orNull(c["shareable"]), PrivateNotes.shareable(env))
        }
    }

    @Test fun aRecordIsCleanedLikeTheWeb() {
        for (c in cases("records")) {
            val rec = c.getValue("in").jsonObject
            val out = PrivateNotes.takeNotesOut(rec)
            assertEquals(c["out"], out)
            if (c["out"] == rec) assertSame(rec, out)
        }
    }

    @Test fun betweenTwoNotesTheSameOneWins() {
        for (c in cases("newer")) {
            assertEquals("$c", c["out"], JsonObject(PrivateNotes.newerNote(c.getValue("a").jsonObject, c.getValue("b").jsonObject, c.getValue("bIsNewer").jsonPrimitive.boolean)))
        }
    }

    @Test fun ratingAndWritingNotesDoTheSame() = runBlocking {
        for (c in cases("writes")) {
            val b = book()
            for (op in c.getValue("ops").jsonArray.map { it.jsonArray }) {
                if (op[0].jsonPrimitive.content == "rate") b.setRating(subject, op[1].jsonPrimitive.double, op[2].jsonPrimitive.content)
                else b.setPeerNotes(subject, op[1].jsonPrimitive.content)
            }
            val mine = b.ratingsFor(subject).first
            val rec = b.get(subject)!!
            assertEquals("$c", orNull(c["notes"]), rec["notes"])
            assertEquals("$c", orNull(c["rating"]), rec["rating"])
            assertEquals("$c", orNull(c["mine"]), only(mine, "rating", "notes"))
            if (mine != null) assertEquals("others accept it", 1, book().mergeEndorsements(subject, listOf(mine)))
        }
    }

    @Test fun storedNotesAndOtherDevicesEndTheSame() = runBlocking {
        val note = v.getValue("note").jsonPrimitive.content
        for (c in cases("merge")) {
            val name = c.getValue("name").jsonPrimitive.content
            val local = orNull(c["local"]); val remote = orNull(c["remote"])
            val s = PeerBook.MemoryStorage(local?.let { JsonObject(mapOf(subject to it)).toString() })
            val b = book(s)
            if (remote != null) b.mergeFrom(listOf(remote.jsonObject))
            val mine = b.ratingsFor(subject).first
            val rec = b.get(subject)!!
            assertEquals(name, orNull(c["notes"]), rec["notes"])
            assertEquals(name, orNull(c["notesAt"]), rec["notesAt"])
            assertEquals(name, orNull(c["rating"]), rec["rating"])
            assertEquals(name, orNull(c["mine"]), only(mine, "rating", "notes", "issuedAt"))
            assertFalse(name, Json.parseToJsonElement(s.text!!).jsonObject[subject]!!.jsonObject["myRating"].toString().contains(note))
            if (mine != null) assertEquals(name, 1, book().mergeEndorsements(subject, listOf(mine)))
        }
    }

    @Test fun othersOpinionsAreKeptAndPassedOnTheSame() = runBlocking {
        for (c in cases("endorsements")) {
            val name = c.getValue("name").jsonPrimitive.content
            val b = book()
            assertEquals(name, c.getValue("merged").jsonPrimitive.int, b.mergeEndorsements(subject, listOf(c.getValue("envelope").jsonObject)))
            assertEquals(name, c["kept"], b.get(subject)!!["endorsements"])
            assertEquals(name, c["answered"], JsonArray(b.ratingsFor(subject).second))
        }
    }

    /** Giving back the note that was read does not make it new: it would beat one written later elsewhere. */
    @Test fun theSameNoteKeepsItsDate() = runBlocking {
        val b = book()
        val at = b.setPeerNotes(subject, "x")["notesAt"]
        Thread.sleep(5)
        assertEquals(at, b.setRating(subject, 4.0, "x")["notesAt"])
        assertEquals(JsonPrimitive(4), b.get(subject)!!["rating"])
    }
}
