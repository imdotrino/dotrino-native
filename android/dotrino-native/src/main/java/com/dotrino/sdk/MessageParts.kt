package com.dotrino.sdk

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * A big message, rejoined (`parts.js` of `@dotrino/proxy-client` ≥ 0.33). Same piece as
 * `MessageParts.swift`. What does not fit a road (the proxy's 1 MB frame, the direct channel's
 * 64 KiB) leaves in parts, each one SEALED on its own: `{ "__dotrino_part": { id, i, n }, d }`,
 * where `d` is a slice of the whole message's JSON (text) or of its package (bytes). Parts are
 * grouped by the key that sealed them, so nobody else can slip a part into somebody's message.
 *
 * A bad part throws [PartError] with a `code` (`bad-part`, `parts-too-big`): it cannot vanish
 * quietly, because the whole message is lost with it.
 */
class MessageParts(private val now: () -> Long = System::currentTimeMillis) {
    class PartError(message: String, val code: String) : Exception(message)

    private class Pending(val n: Int, val bin: Boolean, var touched: Long) {
        val got = arrayOfNulls<ByteArray>(n)
        var count = 0
        var size = 0
    }

    private val open = HashMap<String, Pending>()
    private var pending = 0L

    /** A message that stopped getting parts for [IDLE_MS]: dropped, and said. */
    var onExpire: (sender: String, id: String, parts: Int, missing: Int) -> Unit = { _, _, _, _ -> }

    /** How many parts of a message being rejoined are in (to show «receiving…»); null if none is open with that id. */
    @Synchronized
    fun progress(sender: String, id: String): Pair<Int, Int>? = open["$sender|$id"]?.let { it.count to it.n }

    /** A part of a message of BYTES (its package, opened): the whole message resolved (bytes as base64) once the last part is in; null until then. */
    fun add(sender: String, packed: BinPack.Packed): JsonElement? {
        val o = packed.json as? JsonObject ?: throw PartError("malformed message part", "bad-part")
        val d = packed.bytesOf(o["d"]) ?: throw PartError("malformed message part", "bad-part")
        val whole = add(sender, o[TAG], d, bin = true) ?: return null
        return try { BinPack.unpack(whole).resolved() } catch (e: Exception) { throw PartError("a message in parts did not join into a message", "bad-part") }
    }

    /** A part of a message of TEXT (a JSON slice in `d`). */
    fun add(sender: String, json: JsonObject): JsonElement? {
        val d = (json["d"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw PartError("malformed message part", "bad-part")
        val whole = add(sender, json[TAG], d.toByteArray(Charsets.UTF_8), bin = false) ?: return null
        return try { Json.parseToJsonElement(String(whole, Charsets.UTF_8)) } catch (e: Exception) { throw PartError("a message in parts did not join into a message", "bad-part") }
    }

    @Synchronized
    private fun add(sender: String, head: JsonElement?, piece: ByteArray, bin: Boolean): ByteArray? {
        val h = head as? JsonObject
        val id = (h?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.content
        val n = (h?.get("n") as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        val i = (h?.get("i") as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
        if (id == null || id.length > 64 || n == null || i == null || n < 2 || n > MAX_PARTS || i < 0 || i >= n) {
            throw PartError("malformed message part", "bad-part")
        }
        expire()
        val key = "$sender|$id"
        val a = open.getOrPut(key) { Pending(n, bin, now()) }
        if (a.n != n || a.bin != bin) {
            drop(key)
            throw PartError("message parts disagree on their count or kind", "bad-part")
        }
        if (a.got[i] == null) {
            if (pending + piece.size > MAX_PENDING) {
                drop(key)
                throw PartError("too much of a message in parts is pending", "parts-too-big")
            }
            a.got[i] = piece
            a.count++
            a.size += piece.size
            pending += piece.size
        }
        a.touched = now()
        if (a.count < a.n) return null
        drop(key)
        val out = ByteArray(a.size)
        var at = 0
        for (p in a.got) { p!!.copyInto(out, at); at += p.size }
        return out
    }

    /** Drops what stopped getting parts. Checked on each part: no timer to keep alive. */
    private fun expire() {
        val t = now()
        for ((key, a) in open.entries.toList()) {
            if (t - a.touched > IDLE_MS) {
                drop(key)
                onExpire(key.substringBeforeLast('|'), key.substringAfterLast('|'), a.n, a.n - a.count)
            }
        }
    }

    private fun drop(key: String) {
        val a = open.remove(key) ?: return
        pending -= a.size
    }

    companion object {
        const val TAG = "__dotrino_part"
        const val MAX_PENDING = 512L * 1024 * 1024
        const val MAX_PARTS = 1 shl 20
        const val IDLE_MS = 5 * 60 * 1000L

        fun isPart(p: JsonElement?): Boolean = (p as? JsonObject)?.get(TAG) is JsonObject

        /** The id and count of a part (from its head), or null if it has none. */
        fun headOf(p: JsonElement?): Pair<String, Int>? {
            val h = (p as? JsonObject)?.get(TAG) as? JsonObject ?: return null
            val id = (h["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            val n = (h["n"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: return null
            return id to n
        }
    }
}
