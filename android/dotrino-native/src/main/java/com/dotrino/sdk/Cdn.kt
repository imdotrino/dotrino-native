package com.dotrino.sdk

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest

/**
 * THE ACCOUNT'S CDN, the part that KEEPS (`@dotrino/proxy-client` docs/cdn-de-la-cuenta.md, 0.67.0).
 *
 * The owner, 2026-12-11: «if you open two messengers, one should be the CDN of the other». A device
 * keeps what ARRIVES sealed also for another device of its account, and hands it over when that
 * device asks. What it keeps is the ENVELOPE, never opened: the `wrap` of the v2 envelope says which
 * encryption keys it is for, so it is kept only for the account's devices that can open it.
 *
 * In memory, while the app lives: a phone is not an always-on device.
 */
object Cdn {
    /** How long it is kept (the owner, 2026-12-11). */
    const val KEEP_MS = 7L * 24 * 60 * 60 * 1000
    /** At most, in memory, between all the recipients; past it, the oldest goes. */
    const val MAX_BYTES = 32L * 1024 * 1024
    /** The biggest wire kept: handing it over it travels as base64 inside an `item`, under the proxy's 768 KB. */
    const val RELAY_MAX_BYTES = 512 * 1024

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * The key of an envelope's wrap for [encPub]: SHA-256 of the canonical JWK `{crv,kty,x,y}`, hex,
     * the first 16 characters (`encKeyId` of `@dotrino/identity`, vault/e2e.js).
     */
    fun wrapKeyOf(encPub: String): String {
        val k = json.parseToJsonElement(encPub) as JsonObject
        val canon = buildJsonObject {
            put("crv", (k["crv"] as JsonPrimitive).content)
            put("kty", (k["kty"] as JsonPrimitive).content)
            put("x", (k["x"] as JsonPrimitive).content)
            put("y", (k["y"] as JsonPrimitive).content)
        }.toString()
        val d = MessageDigest.getInstance("SHA-256").digest(canon.toByteArray(Charsets.UTF_8))
        return d.take(8).joinToString("") { "%02x".format(it) }
    }

    /** Which encryption keys a v2 envelope is for (its `wrap`), or null if this cannot be told. */
    fun sealedFor(text: String): Set<String>? =
        wrapOf(try { json.parseToJsonElement(text) as? JsonObject } catch (_: Exception) { null })

    /** The same for a binary sealed envelope: its `k` is the v2 envelope of the message key. */
    fun sealedFor(bytes: ByteArray): Set<String>? {
        val p = try { BinPack.unpack(bytes) } catch (_: Exception) { return null }
        if (!BinPack.isBinSealed(p)) return null
        return wrapOf((p.json as? JsonObject)?.get("k") as? JsonObject)
    }

    private fun wrapOf(env: JsonObject?): Set<String>? {
        val sealed = env?.get("sealed") as? JsonObject ?: return null
        if ((sealed["v"] as? JsonPrimitive)?.content != "2") return null
        return (sealed["wrap"] as? JsonObject)?.keys
    }

    /** The one form of a public key to index by (`kty|crv|x|y` of its JWK), like `recipientKey` of the JS client. */
    fun recipientKey(pubkey: String): String {
        val k = try { json.parseToJsonElement(pubkey) as? JsonObject } catch (_: Exception) { null }
        val x = (k?.get("x") as? JsonPrimitive)?.content
        val y = (k?.get("y") as? JsonPrimitive)?.content
        if (k == null || x == null || y == null) return pubkey
        return "${(k["kty"] as? JsonPrimitive)?.content}|${(k["crv"] as? JsonPrimitive)?.content}|$x|$y"
    }

    /** What is kept: the wire as it came ([text] or [bytes]) and who sent it. */
    class Kept(val h: String, val to: String, val app: String?, val ts: Long, val text: String?, val bytes: ByteArray?, val from: String) {
        val size: Long get() = text?.length?.toLong()?.times(2) ?: bytes?.size?.toLong() ?: 0
    }

    /**
     * The store. Thread-safe: every call holds its lock. With [dir] it is ON DISK (dueño, 2026-12-15:
     * «al menos entre los miembros del acta»): what the phone received for the other devices of its
     * account survives closing the app, and they get it when they ask. One file per envelope, the wire
     * as it came (sealed: nothing is opened to keep it). Without [dir], in memory, as before.
     */
    class Store(private val keepMs: Long = KEEP_MS, private val maxBytes: Long = MAX_BYTES, private val dir: java.io.File? = null) {
        private val items = LinkedHashMap<String, Kept>()
        private var bytes = 0L

        init {
            if (dir != null) {
                dir.mkdirs()
                val now = System.currentTimeMillis()
                val loaded = dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty().mapNotNull { f ->
                    val k = try { read(f.readText()) } catch (_: Exception) { null }
                    if (k == null || now - k.ts >= keepMs) { f.delete(); null } else k
                }.sortedBy { it.ts }
                for (k in loaded) { items[k.to + "|" + k.h] = k; bytes += k.size }
            }
        }

        private fun fileOf(key: String): java.io.File? = dir?.let { d ->
            val hex = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
            java.io.File(d, hex.take(32) + ".json")
        }

        private fun write(key: String, k: Kept) {
            val f = fileOf(key) ?: return
            val o = buildJsonObject {
                put("h", k.h); put("to", k.to); k.app?.let { put("app", it) }; put("ts", k.ts); put("from", k.from)
                k.text?.let { put("w", it) }
                k.bytes?.let { put("b", java.util.Base64.getEncoder().encodeToString(it)) }
            }
            try {
                val tmp = java.io.File(f.parentFile, f.name + ".tmp")
                tmp.writeText(o.toString())
                if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
            } catch (_: Exception) { /* in memory still: what does not reach the disk is only lost on closing */ }
        }

        private fun read(text: String): Kept? {
            val o = json.parseToJsonElement(text) as? JsonObject ?: return null
            fun s(n: String) = (o[n] as? JsonPrimitive)?.content
            val h = s("h") ?: return null; val to = s("to") ?: return null; val from = s("from") ?: return null
            val ts = s("ts")?.toLongOrNull() ?: return null
            val bytes = s("b")?.let { java.util.Base64.getDecoder().decode(it) }
            val w = s("w")
            if (w == null && bytes == null) return null
            return Kept(h, to, s("app"), ts, w, bytes, from)
        }

        private fun forget(key: String) { fileOf(key)?.delete() }

        @Synchronized fun put(k: Kept) {
            val key = k.to + "|" + k.h
            if (key in items) return
            items[key] = k
            bytes += k.size
            write(key, k)
            val now = System.currentTimeMillis()
            val it = items.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (bytes <= maxBytes && now - e.value.ts < keepMs) continue
                bytes -= e.value.size; it.remove(); forget(e.key)
            }
        }

        /** The fingerprints kept for [to]; [app] null: of every app. */
        @Synchronized fun list(to: String, app: String?): List<String> {
            val now = System.currentTimeMillis()
            return items.values.filter { it.to == to && (app == null || it.app == app) && now - it.ts < keepMs }.map { it.h }
        }

        @Synchronized fun get(to: String, h: String): Kept? =
            items[to + "|" + h]?.takeIf { System.currentTimeMillis() - it.ts < keepMs }

        @Synchronized fun drop(to: String, hashes: List<String>) {
            for (h in hashes) { val key = to + "|" + h; items.remove(key)?.let { bytes -= it.size; forget(key) } }
        }
    }
}
