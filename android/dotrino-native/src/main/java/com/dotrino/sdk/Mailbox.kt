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
    /** The most accepted from a mailbox (as much as is accepted rejoining parts). */
    const val MAX_BYTES = 512L * 1024 * 1024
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

    class MailboxError(message: String, val code: String) : Exception(message)

    /** Something big with no road (§5). It says the same network works: the first thing a user can do without setting anything up. */
    fun needsDirectOrConfig(len: Int, bin: Boolean) = MailboxError(
        "$len ${if (bin) "bytes" else "chars"}: the proxy carries at most 25 MB live and 8 MB waiting for a device that is offline; more than that works on the same network (direct WebRTC), over Bluetooth, or with a TURN server or a mailbox set up in your vault",
        "needs-direct-or-config")

    fun sha256Hex(b: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    fun isNotice(o: JsonElement?): Boolean = (o as? JsonObject)?.get("t")?.let { (it as? JsonPrimitive)?.content } == TAG

    private val b64 = java.util.Base64.getEncoder()
    private val unb64 = java.util.Base64.getDecoder()

    private fun gcm(mode: Int, key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray =
        javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.GCMParameterSpec(128, iv))
            doFinal(data)
        }

    /** The id of the message a notice points to, or null if it brings none (senders before proxy-client 0.71.0). */
    fun messageId(notice: JsonObject): String? =
        (notice["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() && it.length <= 64 }

    /** Encrypts [plain] (the message: a package if [kind] is `bin`, its JSON if `json`) with a fresh key, uploads it once and returns the notice, unsealed. */
    suspend fun post(source: ProfileTransport.Source, plain: ByteArray, kind: String, http: ProfileTransport.Http = ProfileTransport.defaultHttp): JsonObject {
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

    /** Downloads what [notice] says and decrypts it, as `(kind, plain)`. Stops if anything does not match (URL, size, hash, key): nothing half delivered. */
    suspend fun fetch(notice: JsonObject, http: ProfileTransport.Http = ProfileTransport.defaultHttp, onProgress: (Long) -> Unit = {}): Pair<String, ByteArray> {
        fun s(k: String) = (notice[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val get = s("get")
        val url = runCatching { java.net.URI(get) }.getOrNull()
        if (url == null || url.scheme != "https" || url.host.isNullOrEmpty()) throw MailboxError("mailbox: the notice has no https URL", "mailbox-bad-notice")
        val sha = s("sha256")
        if (sha == null || !Regex("^[0-9a-f]{64}$").matches(sha)) throw MailboxError("mailbox: the notice has no sha256", "mailbox-bad-notice")
        val sizeP = notice["size"] as? JsonPrimitive
        val size = sizeP?.takeIf { !it.isString }?.longOrNull
        if (size == null || size <= 0 || size > MAX_BYTES) throw MailboxError("mailbox: the notice has a bad size", "mailbox-bad-notice")
        val kind = s("k")
        if (kind != "bin" && kind != "json") throw MailboxError("mailbox: the notice has a bad kind", "mailbox-bad-notice")
        val key = runCatching { unb64.decode(s("key")) }.getOrNull()
        val iv = runCatching { unb64.decode(s("iv")) }.getOrNull()
        if (key == null || key.size != 32 || iv == null || iv.size != 12) throw MailboxError("mailbox: the notice has a bad key", "mailbox-bad-notice")
        val (status, bytes) = http.download(get!!, size, onProgress)
        if (status !in 200..299) throw MailboxError("mailbox: the download failed ($status)", "mailbox-fetch-failed")
        if (bytes.size.toLong() != size) throw MailboxError("mailbox: got ${bytes.size} bytes, the notice said $size", "mailbox-bad-content")
        if (sha256Hex(bytes) != sha) throw MailboxError("mailbox: the hash does not match", "mailbox-bad-content")
        val plain = try { gcm(javax.crypto.Cipher.DECRYPT_MODE, key, iv, bytes) } catch (e: Exception) {
            throw MailboxError("mailbox: the content does not open with the notice key", "mailbox-bad-content")
        }
        return kind to plain
    }
}
