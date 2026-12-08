package com.dotrino.sdk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * THE PROFILE'S TRANSPORT: what comes out of the vault's `transport` drawer
 * (`dotrino-proxy-client/docs/transporte-del-perfil.md`). The port of `profileTransport.js`, byte
 * for byte: the same TURN credentials and the same signed URLs (golden vectors in the tests).
 *
 * Pure functions over the drawer's values. Whoever has the drawer open calls them and hands out
 * only what is short and expires — TURN credentials or signed URLs —, never the keys.
 */
object ProfileTransport {
    /** The drawer's name, and the acta permission's. */
    const val DRAWER = "transport"
    /** Life of a TURN credential, in seconds. */
    const val TURN_TTL_S = 600L
    /** Life of a mailbox URL when the drawer says nothing. */
    const val MAILBOX_DEFAULT_TTL_H = 24.0
    private const val CF_API = "https://rtc.live.cloudflare.com/v1/turn/keys"

    class TransportError(message: String, val code: String) : Exception(message)

    data class Ice(val iceServers: List<DirectTransport.IceServer>, val expires: Long)
    data class MailboxUrls(val put: String, val get: String, val key: String, val expires: Long)
    data class MailboxConfig(val bucket: String, val keyId: String, val secret: String, val region: String, val endpoint: String, val ttlH: Double)

    /**
     * WHERE THE TRANSPORT COMES FROM: the `transport` option of the JS client. What the app hands
     * to [SealedSession.setTransport]; [VaultSource] is the one that asks the vault.
     */
    interface Source {
        suspend fun ice(): Ice
        suspend fun mailbox(): MailboxUrls
    }

    /**
     * The drawer from the vault ([VaultClient.transportVars]), kept open in memory 5 minutes —
     * with the vault off, that is how long TURN and the mailbox last (§3). [who] goes in the
     * coturn username: the device's short ID, as identity does.
     */
    class VaultSource(private val vault: VaultClient, private val who: String, private val cacheMs: Long = 5 * 60_000L,
                      private val http: Http = defaultHttp) : Source {
        private val lock = Mutex()
        private var vars: Map<String, String>? = null
        private var at = 0L
        private suspend fun vars(): Map<String, String> = lock.withLock {
            val now = System.currentTimeMillis()
            vars?.takeIf { now - at < cacheMs }?.let { return it }
            vault.transportVars().also { vars = it; at = now }
        }
        suspend fun status(): Pair<Boolean, Boolean> = status(vars())
        override suspend fun ice() = iceServersFrom(vars(), who = who, http = http)
        override suspend fun mailbox() = mailboxUrlsFrom(vars())
    }

    /** Codes that retrying does not fix: TURN is not asked again until the next identify. */
    val PERMANENT = setOf("no-turn", "no-transport-permission", "not-paired", "transport-incomplete", "transport-unknown-provider")
    /** After any other failure, TURN is asked again after this long. */
    const val TURN_RETRY_MS = 5 * 60_000L

    /** The `code` of any error of the ecosystem's native layer, or null. */
    fun codeOf(e: Throwable): String? = when (e) {
        is TransportError -> e.code
        is VaultError -> e.code
        is VaultDrawer.DrawerError -> e.code
        is Mailbox.MailboxError -> e.code
        else -> null
    }

    /**
     * THE PROFILE'S TURN ON A DIRECT ROAD (step 4 of the ladder): credentials from [source] put in
     * front of the default STUN, renewed 60 s before they expire. A permanent code (no TURN in
     * the profile, no permission) stops it quietly until [start] is called again; anything else
     * is said through [onWarn] and retried after [TURN_RETRY_MS]. [lastError] keeps the last code.
     */
    class Turn(private val source: Source, private val scope: CoroutineScope, private val onWarn: (String, Throwable?) -> Unit = { _, _ -> }) {
        private var job: Job? = null
        @Volatile var lastError: String? = null; private set
        @Volatile var expires: Long = 0; private set

        @Synchronized fun start(d: DirectTransport) {
            job?.cancel()
            job = scope.launch {
                while (true) {
                    val wait = try {
                        val ice = source.ice()
                        d.setIceServers(ice.iceServers + SealedSession.DEFAULT_STUN)
                        lastError = null; expires = ice.expires
                        maxOf(30_000L, ice.expires - System.currentTimeMillis() - 60_000L)
                    } catch (e: CancellationException) { throw e } catch (e: Exception) {
                        val code = codeOf(e) ?: "turn-failed"
                        lastError = code
                        if (code in PERMANENT) {
                            if (code != "no-turn" && code != "no-transport-permission" && code != "not-paired") onWarn("the profile's TURN is set up wrong ($code)", e)
                            return@launch
                        }
                        onWarn("could not get the profile's TURN credentials ($code)", e)
                        TURN_RETRY_MS
                    }
                    delay(wait)
                }
            }
        }

        @Synchronized fun stop() { job?.cancel(); job = null }
    }

    /** An HTTP call (Cloudflare, the mailbox). Swappable in the tests. */
    fun interface Http {
        suspend fun call(method: String, url: String, headers: Map<String, String>, body: ByteArray?): Pair<Int, ByteArray>
        /**
         * A GET that says how much has come (`onProgress(got)`), for the «receiving…» of a mailbox
         * download. By default all at once; [defaultHttp] reads it in pieces. More than [max] bytes
         * stops it.
         */
        suspend fun download(url: String, max: Long, onProgress: (Long) -> Unit): Pair<Int, ByteArray> =
            call("GET", url, emptyMap(), null).also { (_, b) -> onProgress(b.size.toLong()) }
    }

    /** OkHttp, off the main thread. */
    val defaultHttp = object : Http {
        override suspend fun call(method: String, url: String, headers: Map<String, String>, body: ByteArray?): Pair<Int, ByteArray> =
            withContext(Dispatchers.IO) {
                val b = Request.Builder().url(url)
                headers.forEach { (k, v) -> b.header(k, v) }
                b.method(method, body?.toRequestBody((headers["Content-Type"] ?: "application/octet-stream").toMediaType()))
                client.newCall(b.build()).execute().use { r -> r.code to (r.body?.bytes() ?: ByteArray(0)) }
            }

        override suspend fun download(url: String, max: Long, onProgress: (Long) -> Unit): Pair<Int, ByteArray> =
            withContext(Dispatchers.IO) {
                client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                    val src = r.body?.byteStream() ?: return@use r.code to ByteArray(0)
                    if (r.code !in 200..299) return@use r.code to ByteArray(0)
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    var got = 0L
                    while (true) {
                        val n = src.read(buf)
                        if (n < 0) break
                        got += n
                        if (got > max) throw Mailbox.MailboxError("mailbox: got more than the $max bytes the notice said", "mailbox-bad-content")
                        out.write(buf, 0, n)
                        onProgress(got)
                    }
                    r.code to out.toByteArray()
                }
            }
    }
    private val client by lazy { OkHttpClient() }

    private fun v(vars: Map<String, String>?, k: String) = vars?.get(k)?.trim().orEmpty()

    /** What is set up, without values. */
    fun status(vars: Map<String, String>?): Pair<Boolean, Boolean> = (turnProvider(vars) != null) to (mailboxConfig(vars) != null)

    /** The drawer's TURN provider, or null. An unknown one, or one half set up, is an error. */
    fun turnProvider(vars: Map<String, String>?): String? {
        val p = v(vars, "TURN_PROVIDER")
        if (p.isEmpty()) return null
        return when (p) {
            "cloudflare" -> {
                if (v(vars, "TURN_KEY_ID").isEmpty() || v(vars, "TURN_KEY_API_TOKEN").isEmpty())
                    throw TransportError("transport: TURN_PROVIDER=cloudflare needs TURN_KEY_ID and TURN_KEY_API_TOKEN", "transport-incomplete")
                p
            }
            "coturn" -> {
                if (v(vars, "TURN_URLS").isEmpty() || v(vars, "TURN_SECRET").isEmpty())
                    throw TransportError("transport: TURN_PROVIDER=coturn needs TURN_URLS and TURN_SECRET", "transport-incomplete")
                p
            }
            else -> throw TransportError("transport: unknown TURN_PROVIDER \"$p\" (cloudflare or coturn)", "transport-unknown-provider")
        }
    }

    private fun hmac(alg: String, key: ByteArray, data: String): ByteArray =
        Mac.getInstance(alg).run { init(SecretKeySpec(key, alg)); doFinal(data.toByteArray(Charsets.UTF_8)) }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /**
     * Short TURN credentials. `coturn` (`use-auth-secret`): `username = <expiry>:<who>`,
     * `credential = base64(HMAC-SHA1(TURN_SECRET, username))`. `cloudflare`: its
     * `generate-ice-servers` API.
     */
    suspend fun iceServersFrom(vars: Map<String, String>, who: String = "device", ttl: Long = TURN_TTL_S,
                               now: Long = System.currentTimeMillis(), http: Http = defaultHttp): Ice {
        val provider = turnProvider(vars) ?: throw TransportError("transport: there is no TURN server in this profile", "no-turn")
        val expires = now + ttl * 1000
        if (provider == "coturn") {
            val urls = v(vars, "TURN_URLS").split(Regex("[\\s,]+")).filter { it.isNotEmpty() }
            val name = who.replace(Regex("[^A-Za-z0-9_-]"), "").take(32).ifEmpty { "device" }
            val username = "${expires / 1000}:$name"
            val credential = Crypto.b64(hmac("HmacSHA1", v(vars, "TURN_SECRET").toByteArray(Charsets.UTF_8), username))
            return Ice(listOf(DirectTransport.IceServer(urls, username, credential)), expires)
        }
        val url = "$CF_API/${uriEncode(v(vars, "TURN_KEY_ID"))}/credentials/generate-ice-servers"
        val (status, body) = http.call("POST", url,
            mapOf("Authorization" to "Bearer ${v(vars, "TURN_KEY_API_TOKEN")}", "Content-Type" to "application/json"),
            buildJsonObject { put("ttl", ttl) }.toString().toByteArray(Charsets.UTF_8))
        if (status !in 200..299) throw TransportError("transport: Cloudflare answered $status when asked for TURN credentials", "turn-provider-error")
        val o = runCatching { Json.parseToJsonElement(String(body, Charsets.UTF_8)) as? JsonObject }.getOrNull()
        val raw = o?.get("iceServers")
        val list = when (raw) { is JsonArray -> raw.toList(); is JsonObject -> listOf(raw); else -> emptyList() }
        val servers = list.mapNotNull { e ->
            val s = e as? JsonObject ?: return@mapNotNull null
            val urls = when (val u = s["urls"]) {
                is JsonArray -> u.mapNotNull { (it as? JsonPrimitive)?.content }
                is JsonPrimitive -> listOf(u.content)
                else -> emptyList()
            }
            if (urls.isEmpty()) null
            else DirectTransport.IceServer(urls, s["username"]?.jsonPrimitive?.content, s["credential"]?.jsonPrimitive?.content)
        }
        if (servers.isEmpty()) throw TransportError("transport: Cloudflare answered without ICE servers", "turn-provider-error")
        return Ice(servers, expires)
    }

    /** The mailbox configuration, or null. Half of one is an error. */
    fun mailboxConfig(vars: Map<String, String>?): MailboxConfig? {
        val bucket = v(vars, "MAILBOX_BUCKET"); val keyId = v(vars, "MAILBOX_ACCESS_KEY_ID"); val secret = v(vars, "MAILBOX_SECRET_ACCESS_KEY")
        if (bucket.isEmpty() && keyId.isEmpty() && secret.isEmpty()) return null
        if (bucket.isEmpty() || keyId.isEmpty() || secret.isEmpty())
            throw TransportError("transport: the mailbox needs MAILBOX_BUCKET, MAILBOX_ACCESS_KEY_ID and MAILBOX_SECRET_ACCESS_KEY", "transport-incomplete")
        val region = v(vars, "MAILBOX_REGION").ifEmpty { "us-east-1" }
        val endpoint = v(vars, "MAILBOX_ENDPOINT").ifEmpty { "https://s3.$region.amazonaws.com" }.trimEnd('/')
        if (!endpoint.startsWith("https://")) throw TransportError("transport: MAILBOX_ENDPOINT must be https", "transport-incomplete")
        val ttlRaw = v(vars, "MAILBOX_TTL_HOURS")
        val ttlH = if (ttlRaw.isEmpty()) MAILBOX_DEFAULT_TTL_H else ttlRaw.toDoubleOrNull() ?: Double.NaN
        // SigV4 signs no more than 7 days.
        if (!ttlH.isFinite() || ttlH <= 0 || ttlH > 168) throw TransportError("transport: MAILBOX_TTL_HOURS must be between 1 and 168", "transport-incomplete")
        return MailboxConfig(bucket, keyId, secret, region, endpoint, ttlH)
    }

    private const val UNRESERVED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.~"
    /** RFC 3986, as SigV4 wants it (`encodeURIComponent` plus `!'()*`). */
    private fun uriEncode(s: String): String {
        val sb = StringBuilder()
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xff
            if (c < 0x80 && UNRESERVED.indexOf(c.toChar()) >= 0) sb.append(c.toChar()) else sb.append('%').append("%02X".format(c))
        }
        return sb.toString()
    }

    /** A signed URL (SigV4, `UNSIGNED-PAYLOAD`), path style: `<endpoint>/<bucket>/<key>`. */
    private fun presign(cfg: MailboxConfig, method: String, key: String, now: Long): String {
        val d = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(now))
        val date = d.substring(0, 8)
        val u = java.net.URI(cfg.endpoint)
        val host = if (u.port == -1) u.host else "${u.host}:${u.port}"
        val basePath = (u.rawPath ?: "").trimEnd('/')
        val path = "$basePath/${uriEncode(cfg.bucket)}/${key.split('/').joinToString("/") { uriEncode(it) }}"
        val scope = "$date/${cfg.region}/s3/aws4_request"
        val q = sortedMapOf(
            "X-Amz-Algorithm" to "AWS4-HMAC-SHA256",
            "X-Amz-Credential" to "${cfg.keyId}/$scope",
            "X-Amz-Date" to d,
            "X-Amz-Expires" to (cfg.ttlH * 3600).toLong().toString(),
            "X-Amz-SignedHeaders" to "host",
        )
        val query = q.entries.joinToString("&") { "${uriEncode(it.key)}=${uriEncode(it.value)}" }
        val canonical = listOf(method, path, query, "host:$host\n", "host", "UNSIGNED-PAYLOAD").joinToString("\n")
        val toSign = listOf("AWS4-HMAC-SHA256", d, scope, hex(java.security.MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8)))).joinToString("\n")
        var k = hmac("HmacSHA256", ("AWS4" + cfg.secret).toByteArray(Charsets.UTF_8), date)
        k = hmac("HmacSHA256", k, cfg.region)
        k = hmac("HmacSHA256", k, "s3")
        k = hmac("HmacSHA256", k, "aws4_request")
        val sig = hex(hmac("HmacSHA256", k, toSign))
        return "${u.scheme}://$host$path?$query&X-Amz-Signature=$sig"
    }

    /** Two signed URLs for ONE new mailbox object: `put` to upload it, `get` for the recipient. The name is random. */
    fun mailboxUrlsFrom(vars: Map<String, String>, now: Long = System.currentTimeMillis(), key: String? = null): MailboxUrls {
        val cfg = mailboxConfig(vars) ?: throw TransportError("transport: there is no mailbox in this profile", "no-mailbox")
        val name = key ?: "dotrino/${hex(Crypto.randomBytes(16))}"
        return MailboxUrls(presign(cfg, "PUT", name, now), presign(cfg, "GET", name, now), name, now + (cfg.ttlH * 3600 * 1000).toLong())
    }
}
