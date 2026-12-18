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
        /** Asks in a row with no new part. */
        var asks = 0
    }

    private val open = HashMap<String, Pending>()
    private var pending = 0L

    /** A message that got no new part after [MAX_ASKS] asks: dropped, and said. */
    var onExpire: (sender: String, id: String, parts: Int, missing: Int) -> Unit = { _, _, _, _ -> }

    /**
     * PARTS STOPPED COMING (owner, 2026-12-18: «se debe comprobar la integridad, si dejo de bajar debe
     * volver a solicitar»): ask [sender] for [miss] (`__dotrino_parts_ask`). [asks]: 1 to [MAX_ASKS].
     */
    var onAsk: (sender: String, id: String, miss: List<Int>, parts: Int, got: Int, asks: Int) -> Unit = { _, _, _, _, _, _ -> }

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
        tick()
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
            a.asks = 0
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

    /**
     * What got no part for [IDLE_MS]: its missing parts are asked for ([onAsk]); after [MAX_ASKS]
     * asks with no new one, dropped and said ([onExpire]). The session calls it every few seconds
     * (and each part does): a message that stopped must not wait for another part to be noticed.
     */
    fun tick() {
        val due = mutableListOf<() -> Unit>()
        synchronized(this) {
            val t = now()
            for ((key, a) in open.entries.toList()) {
                if (t - a.touched <= IDLE_MS) continue
                val sender = key.substringBeforeLast('|'); val id = key.substringAfterLast('|')
                if (a.asks >= MAX_ASKS) {
                    drop(key)
                    due += { onExpire(sender, id, a.n, a.n - a.count) }
                    continue
                }
                a.asks++
                a.touched = t
                val miss = (0 until a.n).filter { a.got[it] == null }.take(MAX_MISS)
                val asks = a.asks; val got = a.count
                due += { onAsk(sender, id, miss, a.n, got, asks) }
            }
        }
        // Outside the lock: the callbacks send.
        due.forEach { it() }
    }

    private fun drop(key: String) {
        val a = open.remove(key) ?: return
        pending -= a.size
    }

    companion object {
        const val TAG = "__dotrino_part"
        const val MAX_PENDING = 512L * 1024 * 1024
        const val MAX_PARTS = 1 shl 20
        /** Without a new part this long, the missing ones are asked for; [MAX_ASKS] times, then it is lost. */
        const val IDLE_MS = 30 * 1000L
        const val MAX_ASKS = 3
        /** Asked at once: the rest, in the next ask. */
        const val MAX_MISS = 1024
        /** «These parts are missing» (`PARTS_ASK_TAG` of `parts.js`): `{ __dotrino_parts_ask: { id, miss } }`, sealed. */
        const val ASK_TAG = "__dotrino_parts_ask"

        fun isPart(p: JsonElement?): Boolean = (p as? JsonObject)?.get(TAG) is JsonObject
        fun isAsk(p: JsonElement?): Boolean = (p as? JsonObject)?.get(ASK_TAG) is JsonObject

        fun ask(id: String, miss: List<Int>): JsonObject = JsonObject(mapOf(ASK_TAG to JsonObject(mapOf(
            "id" to JsonPrimitive(id), "miss" to kotlinx.serialization.json.JsonArray(miss.map { JsonPrimitive(it) })))))

        /** A valid ask: its id and the parts (no repeats), or null. */
        fun readAsk(p: JsonElement?): Pair<String, List<Int>>? {
            val a = (p as? JsonObject)?.get(ASK_TAG) as? JsonObject ?: return null
            val id = (a["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.length <= 64 } ?: return null
            val miss = (a["miss"] as? kotlinx.serialization.json.JsonArray) ?: return null
            if (miss.isEmpty() || miss.size > MAX_MISS) return null
            val out = miss.map { e -> (e as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull?.takeIf { it in 0 until MAX_PARTS } ?: return null }
            return id to out.distinct()
        }

        /** The id and count of a part (from its head), or null if it has none. */
        fun headOf(p: JsonElement?): Pair<String, Int>? {
            val h = (p as? JsonObject)?.get(TAG) as? JsonObject ?: return null
            val id = (h["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            val n = (h["n"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: return null
            return id to n
        }
    }
}

/**
 * What went out in parts, SEALED, to resend what is asked for ([MessageParts.ASK_TAG]): by message
 * id, its parts and the keys they were sealed to (only a holder of one of them gets them again).
 * An hour, and [MAX_BYTES] in all (the oldest go).
 */
class SentParts(private val now: () -> Long = System::currentTimeMillis) {
    class Entry(val parts: List<ByteArray>, val keys: List<String>, val bytes: Long, val at: Long)
    private val map = LinkedHashMap<String, Entry>()
    private var bytes = 0L

    @Synchronized
    fun keep(id: String, parts: List<ByteArray>, keys: List<String>) {
        val size = parts.sumOf { it.size.toLong() }
        if (size > MAX_BYTES || keys.isEmpty()) return
        sweep()
        map.remove(id)?.let { bytes -= it.bytes }
        map[id] = Entry(parts, keys, size, now())
        bytes += size
        val it = map.entries.iterator()
        while (bytes > MAX_BYTES && it.hasNext()) { val e = it.next(); if (e.key == id) continue; bytes -= e.value.bytes; it.remove() }
    }

    @Synchronized
    fun get(id: String): Entry? { sweep(); return map[id] }

    private fun sweep() {
        val t = now()
        val it = map.entries.iterator()
        while (it.hasNext()) { val e = it.next(); if (t - e.value.at <= KEEP_MS) break; bytes -= e.value.bytes; it.remove() }
    }

    companion object {
        const val KEEP_MS = 60 * 60 * 1000L
        const val MAX_BYTES = 256L * 1024 * 1024
    }
}
