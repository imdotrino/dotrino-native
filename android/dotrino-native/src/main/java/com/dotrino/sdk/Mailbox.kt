package com.dotrino.sdk

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * THE PROFILE'S MAILBOX (`dotrino-proxy-client/docs/transporte-del-perfil.md` §4): the port of
 * `mailbox.js`. For what passes one part (768 KB) when there is no direct channel: the sender
 * encrypts the message ONCE with a fresh AES-256-GCM key, uploads it to ITS bucket with a signed
 * URL, and sends each device a small sealed notice with the URL, the key and the hash. The
 * recipient downloads, checks the hash and decrypts. It needs nothing set up. The bucket deletes
 * by itself (its expiry rule).
 */
object Mailbox {
    const val TAG = "__dotrino_mailbox"
    /** The most accepted from a mailbox, adding up its parts (owner, 2026-12-15: past 512 MB). */
    const val MAX_BYTES = 2L * 1024 * 1024 * 1024
    /** Up to this much plain, one object; more, objects of this size, each with its own signed URL and cipher (`MAILBOX_PART_BYTES` of mailbox.js). */
    const val PART_BYTES = 64 * 1024 * 1024
    /** The most taken from a single object (notices from before 0.75.0 were one, up to 512 MB). */
    private const val SINGLE_MAX_BYTES = 512L * 1024 * 1024 + 16
    private const val MAX_PARTS = 64
    /** `PROXY_PART_BYTES`: one message of the proxy. What passes it goes in parts (owner, 2026-12-15). */
    const val PROXY_PART_BYTES = 768 * 1024
    /** `RELAY_MAX_BYTES`: the most that goes through the proxy LIVE, in parts (25 MB of file). */
    const val RELAY_MAX_BYTES = 25 * 1024 * 1024 + 64 * 1024
    /** `QUEUE_MAX_BYTES`: the most that WAITS in the proxy's queue, in parts (8 MB of file). */
    const val QUEUE_MAX_BYTES = 8 * 1024 * 1024 + 64 * 1024
    /** `DIRECT_WAIT_MS`: how long something big waits for a direct channel before the mailbox. */
    const val DIRECT_WAIT_MS = 10_000L
    /** The download is counted in blocks of 64 KiB, not bytes: `got * 100` must fit an Int with 512 MB (as `MAILBOX_PROGRESS_BLOCK` in mailbox.js). */
    const val PROGRESS_BLOCK = 64 * 1024

    class MailboxError(message: String, val code: String, val status: Int? = null) : Exception(message)

    /**
     * Did it fail for something that can pass on its own? No network, a cut halfway, or the bucket
     * with a 5xx/429 do: the notice is tried again (the queue's is not acknowledged). A bad notice,
     * content that does not match, or a 4xx (the URL expired, the object is gone) do not.
     */
    fun transient(e: Throwable): Boolean {
        val m = e as? MailboxError ?: return true
        if (m.code != "mailbox-fetch-failed") return false
        val st = m.status ?: return true
        return st >= 500 || st == 429 || st == 408
    }

    /** Something big with no road (§5). It says the same network works: the first thing a user can do without setting anything up. */
    fun needsDirectOrConfig(len: Int, bin: Boolean) = MailboxError(
        "$len ${if (bin) "bytes" else "chars"}: the proxy carries at most 25 MB live and 8 MB waiting for a device that is offline; more than that works on the same network (direct WebRTC), over Bluetooth, or with a TURN server or a mailbox set up in your vault",
        "needs-direct-or-config")

    fun sha256Hex(b: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    fun isNotice(o: JsonElement?): Boolean = (o as? JsonObject)?.get("t")?.let { (it as? JsonPrimitive)?.content } == TAG

    /**
     * «COULD NOT DOWNLOAD IT» (`MAILBOX_NACK_TAG` of mailbox.js, owner 2026-12-15): whoever cannot
     * download a notice tells the sender, sealed, with the message id and the instance (`rid`) the
     * notice carried; the sender resends it by the next step. `{ t, id, rid, via, code, status? }`.
     */
    const val NACK_TAG = "__dotrino_mailbox_nack"
    fun isNack(o: JsonElement?): Boolean = (o as? JsonObject)?.let {
        (it["t"] as? JsonPrimitive)?.content == NACK_TAG && (it["id"] as? JsonPrimitive)?.isString == true
    } ?: false

    private val b64 = java.util.Base64.getEncoder()
    private val unb64 = java.util.Base64.getDecoder()

    private fun gcm(mode: Int, key: ByteArray, iv: ByteArray, data: ByteArray, aad: ByteArray? = null): ByteArray =
        javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.GCMParameterSpec(128, iv))
            if (aad != null) updateAAD(aad)
            doFinal(data)
        }

    /** The nonce of part [i]: the notice's iv with its last 4 bytes plus [i] (`partNonce` of mailbox.js). */
    private fun partNonce(iv: ByteArray, i: Int): ByteArray {
        val out = iv.copyOf()
        val b = java.nio.ByteBuffer.wrap(out)
        b.putInt(8, b.getInt(8) + i)
        return out
    }
    /** `i/n` authenticated in each part: a part moved or a missing last one does not open. */
    private fun partAad(i: Int, n: Int) = "$TAG:$i/$n".toByteArray(Charsets.UTF_8)

    /** The id of the message a notice points to, or null if it brings none (senders before proxy-client 0.71.0). */
    fun messageId(notice: JsonObject): String? =
        (notice["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() && it.length <= 64 }

    /** Encrypts [plain] (the message: a package if [kind] is `bin`, its JSON if `json`) with a fresh key, uploads it once and returns the notice, unsealed. */
    suspend fun post(source: ProfileTransport.Source, plain: ByteArray, kind: String, http: ProfileTransport.Http = ProfileTransport.defaultHttp): JsonObject {
        if (plain.size > PART_BYTES) return postParts(source, plain, kind, http)
        val box = source.mailbox()
        val rnd = java.security.SecureRandom()
        val key = ByteArray(32).also { rnd.nextBytes(it) }
        val iv = ByteArray(12).also { rnd.nextBytes(it) }
        val bytes = gcm(javax.crypto.Cipher.ENCRYPT_MODE, key, iv, plain)
        val (status, _) = http.call("PUT", box.put, emptyMap(), bytes)
        if (status !in 200..299) throw MailboxError("mailbox: the upload failed ($status)", "mailbox-upload-failed")
        return buildJsonObject {
            put("t", TAG); put("get", box.get); put("sha256", sha256Hex(bytes)); put("size", bytes.size); put("k", kind)
            put("key", b64.encodeToString(key)); put("iv", b64.encodeToString(iv)); put("expires", box.expires)
        }
    }

    /** More than [PART_BYTES]: one signed URL and one cipher per part, the same key. */
    private suspend fun postParts(source: ProfileTransport.Source, plain: ByteArray, kind: String, http: ProfileTransport.Http): JsonObject {
        val n = (plain.size + PART_BYTES - 1) / PART_BYTES
        if (n > MAX_PARTS || plain.size.toLong() + 16L * n > MAX_BYTES) throw MailboxError("mailbox: ${plain.size} bytes is more than the mailbox takes ($MAX_BYTES)", "mailbox-too-big")
        val rnd = java.security.SecureRandom()
        val key = ByteArray(32).also { rnd.nextBytes(it) }
        val iv = ByteArray(12).also { rnd.nextBytes(it) }
        val parts = mutableListOf<JsonObject>()
        var expires = Long.MAX_VALUE
        var size = 0L
        for (i in 0 until n) {
            val box = source.mailbox()
            val chunk = plain.copyOfRange(i * PART_BYTES, minOf(plain.size, (i + 1) * PART_BYTES))
            val bytes = gcm(javax.crypto.Cipher.ENCRYPT_MODE, key, partNonce(iv, i), chunk, partAad(i, n))
            val (status, _) = http.call("PUT", box.put, emptyMap(), bytes)
            if (status !in 200..299) throw MailboxError("mailbox: the upload of part ${i + 1} of $n failed ($status)", "mailbox-upload-failed")
            parts += buildJsonObject { put("get", box.get); put("sha256", sha256Hex(bytes)); put("size", bytes.size) }
            size += bytes.size
            expires = minOf(expires, box.expires)
        }
        return buildJsonObject {
            put("t", TAG); put("parts", kotlinx.serialization.json.JsonArray(parts)); put("size", size); put("k", kind)
            put("key", b64.encodeToString(key)); put("iv", b64.encodeToString(iv)); put("expires", expires)
        }
    }

    private fun httpsUrl(get: String?, what: String): String {
        val url = runCatching { java.net.URI(get) }.getOrNull()
        if (url == null || url.scheme != "https" || url.host.isNullOrEmpty()) throw MailboxError("mailbox: $what has no https URL", "mailbox-bad-notice")
        return get!!
    }
    private fun sha256Of(o: JsonObject, what: String): String {
        val sha = (o["sha256"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (sha == null || !Regex("^[0-9a-f]{64}$").matches(sha)) throw MailboxError("mailbox: $what has no sha256", "mailbox-bad-notice")
        return sha
    }
    private fun sizeOf(o: JsonObject): Long? = (o["size"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

    /** A notice in parts: checked whole before downloading anything, then each part downloaded, checked and decrypted into the message. */
    private suspend fun fetchParts(notice: JsonObject, parts: kotlinx.serialization.json.JsonArray, kind: String, key: ByteArray, iv: ByteArray, http: ProfileTransport.Http, onProgress: (Long) -> Unit): Pair<String, ByteArray> {
        if (parts.size < 2 || parts.size > MAX_PARTS) throw MailboxError("mailbox: the notice has bad parts", "mailbox-bad-notice")
        val list = parts.map { el ->
            val p = el as? JsonObject ?: throw MailboxError("mailbox: the notice has bad parts", "mailbox-bad-notice")
            val get = httpsUrl((p["get"] as? JsonPrimitive)?.takeIf { it.isString }?.content, "a part")
            val sha = sha256Of(p, "a part")
            val size = sizeOf(p)
            if (size == null || size <= 16 || size > PART_BYTES + 16L) throw MailboxError("mailbox: a part has a bad size", "mailbox-bad-notice")
            Triple(get, sha, size)
        }
        val total = list.sumOf { it.third }
        if (total != sizeOf(notice) || total > MAX_BYTES) throw MailboxError("mailbox: the notice has a bad size", "mailbox-bad-notice")
        val n = list.size
        val plain = ByteArray((total - 16L * n).toInt())
        var at = 0
        var done = 0L
        for ((i, part) in list.withIndex()) {
            val (get, sha, size) = part
            val (status, bytes) = http.download(get, size) { got -> onProgress(done + got) }
            if (status !in 200..299) throw MailboxError("mailbox: the download of part ${i + 1} of $n failed ($status)", "mailbox-fetch-failed", status)
            if (bytes.size.toLong() != size) throw MailboxError("mailbox: part ${i + 1} has ${bytes.size} bytes, the notice said $size", "mailbox-bad-content")
            if (sha256Hex(bytes) != sha) throw MailboxError("mailbox: the hash of part ${i + 1} does not match", "mailbox-bad-content")
            val chunk = try { gcm(javax.crypto.Cipher.DECRYPT_MODE, key, partNonce(iv, i), bytes, partAad(i, n)) } catch (e: Exception) {
                throw MailboxError("mailbox: part ${i + 1} does not open with the notice key", "mailbox-bad-content")
            }
            chunk.copyInto(plain, at)
            at += chunk.size
            done += size
        }
        return kind to plain
    }

    /** Downloads what [notice] says and decrypts it, as `(kind, plain)`. Stops if anything does not match (URL, size, hash, key): nothing half delivered. */
    suspend fun fetch(notice: JsonObject, http: ProfileTransport.Http = ProfileTransport.defaultHttp, onProgress: (Long) -> Unit = {}): Pair<String, ByteArray> {
        fun s(k: String) = (notice[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (notice.containsKey("parts")) {
            val kind = s("k")
            if (kind != "bin" && kind != "json") throw MailboxError("mailbox: the notice has a bad kind", "mailbox-bad-notice")
            val key = runCatching { unb64.decode(s("key")) }.getOrNull()
            val iv = runCatching { unb64.decode(s("iv")) }.getOrNull()
            if (key == null || key.size != 32 || iv == null || iv.size != 12) throw MailboxError("mailbox: the notice has a bad key", "mailbox-bad-notice")
            val parts = notice["parts"] as? kotlinx.serialization.json.JsonArray ?: throw MailboxError("mailbox: the notice has bad parts", "mailbox-bad-notice")
            return fetchParts(notice, parts, kind, key, iv, http, onProgress)
        }
        val get = s("get")
        val url = runCatching { java.net.URI(get) }.getOrNull()
        if (url == null || url.scheme != "https" || url.host.isNullOrEmpty()) throw MailboxError("mailbox: the notice has no https URL", "mailbox-bad-notice")
        val sha = s("sha256")
        if (sha == null || !Regex("^[0-9a-f]{64}$").matches(sha)) throw MailboxError("mailbox: the notice has no sha256", "mailbox-bad-notice")
        val sizeP = notice["size"] as? JsonPrimitive
        val size = sizeP?.takeIf { !it.isString }?.longOrNull
        if (size == null || size <= 0 || size > SINGLE_MAX_BYTES) throw MailboxError("mailbox: the notice has a bad size", "mailbox-bad-notice")
        val kind = s("k")
        if (kind != "bin" && kind != "json") throw MailboxError("mailbox: the notice has a bad kind", "mailbox-bad-notice")
        val key = runCatching { unb64.decode(s("key")) }.getOrNull()
        val iv = runCatching { unb64.decode(s("iv")) }.getOrNull()
        if (key == null || key.size != 32 || iv == null || iv.size != 12) throw MailboxError("mailbox: the notice has a bad key", "mailbox-bad-notice")
        val (status, bytes) = http.download(get!!, size, onProgress)
        if (status !in 200..299) throw MailboxError("mailbox: the download failed ($status)", "mailbox-fetch-failed", status)
        if (bytes.size.toLong() != size) throw MailboxError("mailbox: got ${bytes.size} bytes, the notice said $size", "mailbox-bad-content")
        if (sha256Hex(bytes) != sha) throw MailboxError("mailbox: the hash does not match", "mailbox-bad-content")
        val plain = try { gcm(javax.crypto.Cipher.DECRYPT_MODE, key, iv, bytes) } catch (e: Exception) {
            throw MailboxError("mailbox: the content does not open with the notice key", "mailbox-bad-content")
        }
        return kind to plain
    }
}
