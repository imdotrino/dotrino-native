package com.dotrino.sdk

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * THE PRIVATE NOTE DOES NOT TRAVEL INSIDE THE RATING: `vault/privateNotes.js` of the identity
 * (≥ 0.146.5), and `PrivateNotes.swift` is its twin. The three give the same on the same vectors
 * (`privateNotes` in `vectors.json`).
 *
 * The note used to go INSIDE the signed envelope `myRating`, which apps hand over whole to whoever
 * asks (`RATING_QUERY`). The rule: **the book never keeps an envelope with a note**.
 *   · MY note moves to my record (`notes`, dated `notesAt`); the envelope is left without note and
 *     WITHOUT SIGNATURE (it covered the note) until [PeerBook] signs it again. Meanwhile nobody gets it.
 *   · Somebody else's note is thrown away: the number still counts for me, but without a signature
 *     it is not passed on.
 */
internal object PrivateNotes {
    const val MAX = 500

    private fun text(o: JsonObject, k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun time(o: JsonObject?, k: String) = (o?.get(k) as? JsonPrimitive)?.longOrNull ?: 0

    /** Anything where the note goes, also what is not text: the signature takes that as empty, so it could slip through. */
    fun hasNote(env: JsonObject?): Boolean {
        val n = env?.get("notes") ?: return false
        return n !is JsonNull && !(n is JsonPrimitive && n.isString && n.content.isEmpty())
    }

    /** The envelope with its own fields and no more. If it had a note, without note and without signature. */
    fun withoutNote(env: JsonObject): JsonObject {
        val out = linkedMapOf<String, JsonElement>()
        for (k in listOf("subject", "rating")) env[k]?.let { out[k] = it }
        out["notes"] = JsonPrimitive("")
        for (k in listOf("ratedBy", "issuedAt")) env[k]?.let { out[k] = it }
        if (!hasNote(env)) text(env, "signature")?.let { out["signature"] = JsonPrimitive(it) }
        return JsonObject(out)
    }

    /** What may be given to another person of a kept rating: signed and without note, or nothing. */
    fun shareable(env: JsonObject?): JsonObject? =
        if (env == null || hasNote(env) || text(env, "signature") == null) null else withoutNote(env)

    /**
     * A record without notes inside its envelopes; THE SAME object if there was none. The note of the
     * envelope wins over the record's if it is later: a device not updated yet can still write one,
     * and one you changed or erased here does not come back.
     */
    fun takeNotesOut(rec: JsonObject): JsonObject {
        val patch = linkedMapOf<String, JsonElement>()
        val mine = rec["myRating"] as? JsonObject
        if (mine != null && hasNote(mine)) {
            patch["myRating"] = withoutNote(mine)
            val note = text(mine, "notes")
            if (note != null && time(mine, "issuedAt") > time(rec, "notesAt")) {
                patch["notes"] = JsonPrimitive(note)
                patch["notesAt"] = mine.getValue("issuedAt")
            }
        } else if (rec["notes"] != null && time(rec, "notesAt") == 0L && time(mine, "issuedAt") != 0L) {
            // Before, the note only changed when rating: that is its date, also for an erased one.
            patch["notesAt"] = mine!!.getValue("issuedAt")
        }
        val endorsements = rec["endorsements"] as? JsonArray
        if (endorsements != null && endorsements.any { hasNote(it as? JsonObject) }) {
            patch["endorsements"] = JsonArray(endorsements.map { e -> if (e is JsonObject && hasNote(e)) withoutNote(e) else e })
        }
        return if (patch.isEmpty()) rec else JsonObject(rec + patch)
    }

    /**
     * Which note stays when merging two CLEAN records: the date of the NOTE decides, not the record's
     * (that one changes by just seeing the person). [bIsNewer] decides only between undated notes.
     */
    fun newerNote(a: JsonObject, b: JsonObject, bIsNewer: Boolean): Map<String, JsonElement> {
        val at = time(a, "notesAt"); val bt = time(b, "notesAt")
        val from = if (bt > at || (at == 0L && bt == 0L && bIsNewer && b["notes"] != null)) b else a
        return listOf("notes", "notesAt").mapNotNull { k -> from[k]?.let { k to it } }.toMap()
    }
}
