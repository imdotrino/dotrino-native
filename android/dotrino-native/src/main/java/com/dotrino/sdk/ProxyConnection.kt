package com.dotrino.sdk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * ONE connection to the proxy, speaking the same frames as `@dotrino/proxy-client`
 * (`src/client.js`): `connected` gives the token, `identify` binds my key, a directed
 * message goes `{ to_publickey, message }` and arrives as `{ type:'message', from, message }`.
 *
 * EVERY MESSAGE LEAVES BINARY (0.42.0): a binary frame whose body is the package of the payload
 * ([BinPack]), or a binary sealed envelope. Only the transport's control frames that the JS
 * client reads as text — the greeting and the direct road's signalling — stay text. The whole
 * network speaks binary, so nothing asks the proxy first.
 *
 * It does not reconnect by itself: whoever owns it (one per account, while the approvals
 * screen is open) decides what a dropped connection means. A dead socket fails every
 * pending request with its reason instead of leaving it to time out.
 */
/**
 * [app]: WHICH app this connection is (`vault`, `messenger`…; websocket-proxy ≥ 1.4.0). On a
 * phone every Dotrino app speaks with the same key (the phone's profile), so the proxy needs
 * to know which one to ring and whose queued messages to hand over: without it, the last app
 * to subscribe got every ring and the first to connect drained everyone's queue. Routing, not
 * content. `null`: as before, everything.
 */
class ProxyConnection(
    private val url: String,
    val app: String? = null,
    /** Where the traffic is counted ([TrafficStats]). A session passes ONE for all its reconnections. */
    val traffic: TrafficStats = TrafficStats(),
    /** What it keeps for the account's other devices ([Cdn.Store]). A session passes ONE for all its reconnections. */
    private val cdnStore: Cdn.Store = Cdn.Store(),
) {
    init { require(app == null || Regex("^[a-z0-9][a-z0-9-]{0,31}$").matches(app)) { "app: \"$app\" is not a valid app name" } }

    companion object {
        const val HELLO_TAG = "__cc_hello__"
        /** The account's CDN (`@dotrino/proxy-client` docs/cdn-de-la-cuenta.md): the transport's, never the app's. */
        const val CDN_TAG = "__dotrino_cdn__"
        /** The `app` of an `ask` from a connection with no app of its own. */
        const val CDN_APP = "cdn"
        const val CDN_MAX_HASHES = 500
        private const val CDN_SEEN_MAX = 5000
        private const val CDN_CONFIRM_MS = 30_000L

        /**
         * The fingerprint of a wire (docs/cdn-de-la-cuenta.md): sha-256 of `"s" + text` (UTF-8) or of
         * `0x62 + bytes`, its first 16 bytes in lowercase hex. The same in JS and Swift.
         */
        fun cdnHash(text: String): String = cdnDigest(("s" + text).toByteArray(Charsets.UTF_8))
        fun cdnHash(bytes: ByteArray): String = cdnDigest(byteArrayOf(0x62) + bytes)
        private fun cdnDigest(b: ByteArray): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(b).copyOf(16).joinToString("") { "%02x".format(it) }
        /**
         * What this library understands, said in the greeting (`SPEAKS` of the JS client). `binary`:
         * packages and binary frames ([BinPack]); a JS client ≥ 0.36 only sends bytes to whoever
         * said it.
         */
        val SPEAKS = listOf("binary")

        /** The road of a direct channel, as an [Incoming.via]: `bluetooth`, or `webrtc` (direct or through the profile's TURN). */
        fun directVia(route: String?): String = if (route == "bluetooth") "bluetooth" else "webrtc"

        /**
         * A message that arrived as a PACKAGE (a binary frame, or binary over the direct road). A
         * binary sealed envelope keeps its references for [IdentitySealing.openBinary]; anything
         * else reaches the app with its bytes as base64. Null if it is not a package of an object.
         */
        fun incomingPackage(from: String?, fromPubkey: String?, body: ByteArray, queued: Boolean = false, queuedAt: Long? = null, via: String = "proxy"): Incoming? {
            val p = BinPack.unpack(body)
            val payload = (if (BinPack.isBinSealed(p)) p.json else p.resolved()) as? JsonObject ?: return null
            return Incoming(from, fromPubkey, payload, queued, queuedAt, p, via = via)
        }
        private val http: OkHttpClient by lazy {
            OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
        }
        private val json = Json { ignoreUnknownKeys = true }

        /** `queued_at`, in ms. The proxy writes it as an ISO date; read as a number it was always null. */
        internal fun queuedAtOf(o: JsonObject): Long? {
            val t = (o["queued_at"] as? JsonPrimitive)?.content ?: return null
            return t.toLongOrNull() ?: runCatching { java.time.Instant.parse(t).toEpochMilli() }.getOrNull()
        }
    }

    /** A directed message: who sent it (connection token and, if identified, key) and its payload. */
    data class Incoming(
        val from: String?,
        val fromPubkey: String?,
        val payload: JsonObject,
        /** It waited in the proxy's offline queue (and since when). */
        val queued: Boolean = false,
        val queuedAt: Long? = null,
        /** The package it came in, when it came binary ([BinPack]); a binary sealed envelope is opened from here. */
        val packed: BinPack.Packed? = null,
        /** The queue's acknowledgement, when it came from the queue with a `qid` ([QueueAck]). */
        val ack: QueueAck? = null,
        /**
         * The road it came by: `proxy`, `webrtc`, `bluetooth` or `cdn` (another device of the account).
         * The chat says it in its «receiving…» (owner, 2026-12-16).
         */
        val via: String = "proxy",
    )

    /**
     * THE QUEUE'S ACKNOWLEDGEMENT (websocket-proxy ≥ 1.16.0; dueño, 2026-12-15: the phone woken by the
     * ring died with the queue in memory and the message was gone). What comes from the queue with a
     * `qid` stays in the proxy until it is acknowledged. It goes when the last hold is released: the
     * connection holds it while its listeners run, and whoever finishes later (opening the envelope,
     * the mailbox, the parts) holds it too. [keep] cancels it: not acknowledged, the proxy hands it
     * over again on the next connection (a passing failure, like the mailbox with no network).
     */
    class QueueAck internal constructor(private val send: () -> Unit) {
        private val holds = java.util.concurrent.atomic.AtomicInteger(1)
        private val over = java.util.concurrent.atomic.AtomicBoolean(false)
        fun hold() { holds.incrementAndGet() }
        fun release() { if (holds.decrementAndGet() <= 0 && over.compareAndSet(false, true)) send() }
        fun keep() { over.set(true) }
    }

    class ProxyError(message: String, val code: String) : Exception(message)

    private var ws: WebSocket? = null
    private val connected = CompletableDeferred<String>()
    private val ended = CompletableDeferred<String>()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()
    private val nextId = AtomicInteger(1)
    private val listeners = CopyOnWriteArrayList<(Incoming) -> Unit>()
    @Volatile var closed: String? = null; private set
    var token: String? = null; private set
    /** The proxy node this connection lives on (12 chars), from `connected`. */
    var node: String? = null; private set
    /** What this proxy says it can do (`caps`), or null for a proxy older than that. */
    var caps: List<String>? = null; private set

    /** Transport events besides messages: a peer left (`disconnected`), a channel changed. */
    sealed class Event {
        data class PeerGone(val token: String, val channel: String?) : Event()
        data class Joined(val channel: String, val token: String) : Event()
        data class Left(val channel: String, val token: String) : Event()
        data class PeerIdentity(val token: String, val publickey: String) : Event()
        /** Something about the account's CDN went wrong ([code]: `cdn-…`); it is said, not swallowed. */
        data class Cdn(val code: String, val reason: String) : Event()
        /** Something arrived that is not a frame or package this library knows (`bad-frame`, `bad-pack`). */
        data class Undecodable(val code: String, val reason: String) : Event()
    }
    private val events = CopyOnWriteArrayList<(Event) -> Unit>()
    fun onEvent(l: (Event) -> Unit): () -> Unit { events.add(l); return { events.remove(l) } }
    private fun emit(e: Event) = events.forEach { runCatching { it(e) } }

    // THE GREETING (`helloTo` of the JS client): «this token is this identity». A control
    // frame of the transport, in the clear on purpose: it only carries a PUBLIC key the proxy
    // already bound to the connection at `identify`.
    private val tokenPubkeys = ConcurrentHashMap<String, String>()
    /** The direct road ([useDirect]), for a connection that no [SealedSession] wraps. */
    @Volatile private var direct: DirectTransport? = null
    /** The WebRTC signals over the local network, between members of the record ([enableLanSignals]). */
    @Volatile private var lan: LanSignals? = null
    private val helloSent = ConcurrentHashMap.newKeySet<String>()
    /** The identity I identified as; the greeting says it. */
    @Volatile var myPublickey: String? = null; private set

    /** The audience that goes inside `identify`: the proxy URL without trailing slashes. */
    val audience: String get() = url.trimEnd('/')

    suspend fun connect(timeoutMs: Long = 10_000): String {
        ws = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) = handle(text)
            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) = handleBinary(bytes.toByteArray())
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = die("transport: ${t.message}")
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = die("closed: $code $reason")
        })
        return withTimeout(timeoutMs) { connected.await() }
    }

    fun onMessage(l: (Incoming) -> Unit): () -> Unit { listeners.add(l); return { listeners.remove(l) } }

    fun close() { lan?.stop(); lan = null; ws?.close(1000, "bye"); die("closed by us") }

    /**
     * THE WEBRTC SIGNALS GO OVER THE LOCAL NETWORK when the other end is a member of the record on
     * the same network (proxy-client 0.59.0, `docs/senales-locales.md`): the negotiation does not
     * touch the proxy. Anyone else, or a member elsewhere, still goes through the proxy. Throws
     * when this network has no UDP; then nothing changes.
     */
    fun enableLanSignals(keys: DeviceKeys, members: suspend () -> List<LanSignals.Member>, acquireMulticast: (() -> (() -> Unit))? = null) {
        lan?.stop()
        val l = LanSignals(
            myPub = keys.publickey, keys = keys, members = members, myToken = { token }, app = app,
            onSignal = { _, fromToken, body -> if (fromToken != null) direct?.handleSignal(fromToken, body) },
            acquireMulticast = acquireMulticast,
        )
        l.start()
        lan = l
    }

    /** Suspends until this connection dies, and says why. */
    suspend fun awaitClosed(): String = ended.await()

    private fun die(reason: String) {
        if (closed != null) return
        closed = reason
        ended.complete(reason)
        runCatching { direct?.closeAll() }
        turn?.stop()
        val e = ProxyError(reason, "disconnected")
        connected.completeExceptionally(e)
        pending.values.forEach { it.completeExceptionally(e) }
        pending.clear()
    }

    private fun handle(text: String) {
        traffic.frame(true, utf8Length(text))
        val o = try { json.parseToJsonElement(text) as? JsonObject } catch (_: Exception) { null } ?: return
        val type = o["type"]?.jsonPrimitive?.content
        val id = o["id"]?.jsonPrimitive?.content
        when (type) {
            "connected" -> {
                val t = (o["instance"] ?: o["token"])?.jsonPrimitive?.content
                if (t == null) { die("connected without a token"); return }
                token = t
                node = o["node"]?.jsonPrimitive?.content
                caps = (o["caps"] as? kotlinx.serialization.json.JsonArray)?.map { it.jsonPrimitive.content }
                connected.complete(t)
            }
            "message" -> {
                val ack = ackFor(o)
                try { onTextMessage(o, ack) } finally { ack?.release() }
            }
            "disconnected" -> {
                val t = o["token"]?.jsonPrimitive?.content ?: return
                // The token dies with the connection and is never reused: what it said is forgotten.
                tokenPubkeys.remove(t); helloSent.remove(t); tokenSpeaks.remove(t)
                emit(Event.PeerGone(t, o["channel"]?.jsonPrimitive?.content))
                if (id != null) pending.remove(id)?.complete(o)
            }
            "joined" -> emit(Event.Joined(o["channel"]?.jsonPrimitive?.content ?: return, o["token"]?.jsonPrimitive?.content ?: return))
            "left" -> emit(Event.Left(o["channel"]?.jsonPrimitive?.content ?: return, o["token"]?.jsonPrimitive?.content ?: return))
            "message_sent" -> {
                val w = id?.let { tokenWatch.remove(it) }
                val failed = (o["failed"] as? kotlinx.serialization.json.JsonArray)?.map { it.jsonPrimitive.content }.orEmpty()
                if (w != null && w.first in failed) {
                    tokenPubkeys.remove(w.first); helloSent.remove(w.first); tokenSpeaks.remove(w.first)
                    emit(Event.PeerGone(w.first, null))
                    runCatching { w.third() }
                }
                if (id != null) pending.remove(id)?.complete(o)
            }
            "error" -> if (id != null) pending.remove(id)?.completeExceptionally(
                ProxyError(o["error"]?.jsonPrimitive?.content ?: "proxy error", o["code"]?.jsonPrimitive?.content ?: "proxy-error"))
            else -> if (id != null) pending.remove(id)?.complete(o)
        }
    }

    /** A directed text message from the proxy; [ack] is the queue's, released by the caller after the listeners. */
    private fun onTextMessage(o: JsonObject, ack: QueueAck?) {
        val raw = o["message"] ?: return
        if (raw is JsonPrimitive && raw.isString) {
            val fpk = o["from_publickey"]?.jsonPrimitive?.content
            cdnNoteSeen(cdnHash(raw.content), fpk)
            cdnKeepReceived(raw.content, null, fpk)
        }
        val payload = when (raw) {
            is JsonObject -> raw
            is JsonPrimitive -> try { json.parseToJsonElement(raw.content) as? JsonObject } catch (_: Exception) { null }
            else -> null
        } ?: return
        val from = o["from"]?.jsonPrimitive?.content
        traffic.peer(true, "proxy", from, o["from_publickey"]?.jsonPrimitive?.content ?: from?.let { tokenPubkeys[it] },
            utf8Length(if (raw is JsonPrimitive) raw.content else raw.toString()))
        // The greeting is the transport's: it is answered here and never reaches the app.
        if ((payload["t"] as? JsonPrimitive)?.content == HELLO_TAG) {
            if (from != null) onHello(from, payload)
            return
        }
        // The account's CDN: the transport's too.
        if ((payload["t"] as? JsonPrimitive)?.content == CDN_TAG) {
            onCdn(from, o["from_publickey"]?.jsonPrimitive?.content, payload)
            return
        }
        // The direct road's signalling is a transport control frame: to WebRTC, not the app.
        // With no direct road of its own (a `SealedSession` keeps it), it goes on to the
        // listeners: the session hands it to ITS road. Dropping it here left the session's
        // WebRTC deaf (the `start` and the SDP never arrived) and nothing ever went direct.
        val d = direct
        if (d != null && (payload["t"] as? JsonPrimitive)?.content.let { it == DirectTransport.RTC_TAG || it == BleWire.TAG }) {
            if (from != null) d.handleSignal(from, payload)
            return
        }
        val inc = Incoming(
            from, o["from_publickey"]?.jsonPrimitive?.content, payload,
            queued = o["queued"]?.jsonPrimitive?.content == "true",
            queuedAt = queuedAtOf(o),
            ack = ack,
        )
        listeners.forEach { runCatching { it(inc) } }
    }

    /**
     * A BINARY frame (websocket-proxy ≥ 1.6): the usual header and the `message` raw. The proxy
     * only sends messages this way; what does not open is dropped and said, never guessed.
     */
    private fun handleBinary(raw: ByteArray) {
        traffic.frame(true, raw.size)
        var ack: QueueAck? = null
        try { onBinaryMessage(raw) { ack = it } } finally { ack?.release() }
    }

    private fun onBinaryMessage(raw: ByteArray, gotAck: (QueueAck) -> Unit) {
        val inc = try {
            val (o, body) = BinPack.decodeFrame(raw)
            if (o["type"]?.jsonPrimitive?.content != "message") return
            val ack = ackFor(o)?.also(gotAck)
            val from = o["from"]?.jsonPrimitive?.content
            val fromPubkey = o["from_publickey"]?.jsonPrimitive?.content
            traffic.peer(true, "proxy", from, fromPubkey ?: from?.let { tokenPubkeys[it] }, body.size)
            cdnNoteSeen(cdnHash(body), fromPubkey)
            cdnKeepReceived(null, body, fromPubkey)
            incomingPackage(from, fromPubkey, body,
                queued = o["queued"]?.jsonPrimitive?.content == "true",
                queuedAt = queuedAtOf(o))?.copy(ack = ack)
        } catch (e: BinPack.BadPack) {
            emit(Event.Undecodable(e.code, e.message ?: "")); null
        } ?: return
        listeners.forEach { runCatching { it(inc) } }
    }

    private fun socket(): WebSocket {
        closed?.let { throw ProxyError(it, "disconnected") }
        return ws ?: throw ProxyError("not connected", "disconnected")
    }

    private val ackIds = java.util.Collections.synchronizedList(mutableListOf<Long>())
    private val ackScheduled = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun ackFor(o: JsonObject): QueueAck? {
        val qid = (o["qid"] as? JsonPrimitive)?.longOrNull ?: return null
        return QueueAck { ackQueued(qid) }
    }

    /** The acknowledgements go together, in one frame. With the connection gone they do not: the proxy hands it over again. */
    private fun ackQueued(qid: Long) {
        ackIds.add(qid)
        if (!ackScheduled.compareAndSet(false, true)) return
        cdnScope.launch {
            kotlinx.coroutines.delay(50)
            ackScheduled.set(false)
            val ids = synchronized(ackIds) { ackIds.toList().also { ackIds.clear() } }
            if (ids.isEmpty()) return@launch
            runCatching { send(buildJsonObject { put("type", "queue-ack"); put("ids", kotlinx.serialization.json.JsonArray(ids.map { JsonPrimitive(it) })) }) }
        }
    }

    private fun send(frame: JsonObject) {
        val w = socket()
        val text = frame.toString()
        if (!w.send(text)) throw ProxyError("could not send: socket closing", "disconnected")
        traffic.frame(false, utf8Length(text))
        countPeers(frame, (frame["message"] as? JsonPrimitive)?.content?.let { utf8Length(it) } ?: return)
    }

    /** A message: [header] is the frame without `message`, [body] the package that goes raw. */
    private fun sendBinary(header: JsonObject, body: ByteArray) {
        val w = socket()
        val frame = BinPack.encodeFrame(header, body)
        if (!w.send(okio.ByteString.of(*frame))) throw ProxyError("could not send: socket closing", "disconnected")
        traffic.frame(false, frame.size)
        countPeers(header, body.size)
    }

    /** Whom a message that left through the proxy was for, and how big it was. */
    private fun countPeers(frame: JsonObject, n: Int) {
        (frame["to"] as? kotlinx.serialization.json.JsonArray)?.forEach { t ->
            val tk = t.jsonPrimitive.content
            traffic.peer(false, "proxy", tk, tokenPubkeys[tk], n)
        }
        (frame["to_publickey"] as? kotlinx.serialization.json.JsonArray)?.forEach { k ->
            traffic.peer(false, "proxy", null, k.jsonPrimitive.content, n)
        }
    }

    /** The greeting and the direct road's signalling: the JS client only reads them as text. */
    private fun isControl(payload: JsonObject): Boolean =
        (payload["t"] as? JsonPrimitive)?.content.let { it == HELLO_TAG || it == CDN_TAG || it == DirectTransport.RTC_TAG || it == BleWire.TAG }

    /** A payload to the proxy: control frames as text, everything else as its package. */
    private fun sendPayload(header: JsonObject, payload: JsonObject) {
        if (isControl(payload)) send(JsonObject(header + ("message" to JsonPrimitive(payload.toString()))))
        else sendBinary(header, BinPack.pack(payload))
    }

    /** A request with an `id` whose answer comes back with the same `id`. */
    private suspend fun request(frame: JsonObject, timeoutMs: Long = 10_000): JsonObject {
        val id = "req_${nextId.getAndIncrement()}"
        val d = CompletableDeferred<JsonObject>()
        pending[id] = d
        try {
            send(JsonObject(frame + ("id" to JsonPrimitive(id))))
            return withTimeout(timeoutMs) { d.await() }
        } finally { pending.remove(id) }
    }

    /**
     * Binds this connection to my key: messages written to it arrive here live, and what was
     * queued while I was away gets delivered. The token is the challenge of this connection
     * and goes inside what is signed; `aud` says who it is meant for.
     */
    suspend fun identify(keys: DeviceKeys) = identifyAs(keys.publickey) { keys.sign(Canonical.stringify(it)) }

    /**
     * `identifyAs` of the JS client: [publickey] signs (with [sign], over the canonical data)
     * that it is behind this connection. A profile signs through its own policy
     * ([Profile.signData]), so the signer is given, not the keys.
     */
    suspend fun identifyAs(publickey: String, sign: suspend (JsonObject) -> String) {
        val t = token ?: throw ProxyError("identify before connecting", "disconnected")
        val data = buildJsonObject {
            put("op", "identify"); put("aud", audience); put("publickey", publickey)
            put("token", t); put("ts", System.currentTimeMillis())
        }
        request(buildJsonObject {
            put("type", "identify"); put("data", data); put("signature", sign(data))
            if (app != null) put("app", app)
            // What comes from the queue is acknowledged once it reached the app (proxy ≥ 1.16.0).
            put("queueAck", true)
        })
        myPublickey = publickey
        // The queue was handed over on identifying; NOW ask the account's other devices what they
        // keep for me (docs/cdn-de-la-cuenta.md), so what came from the queue already counts as had.
        if (accountMembers != null) cdnScope.launch { runCatching { cdnAsk() }.onFailure { emit(Event.Cdn("cdn-ask-failed", it.message ?: "")) } }
    }

    // ---------- the account's CDN (`@dotrino/proxy-client` docs/cdn-de-la-cuenta.md) ----------
    //
    // A device that is always on (the terminal, the vault) keeps for 7 days what it sends sealed by
    // pubkey. This side ASKS: on identifying, and 30 s after something arrives from a device of the
    // account (that confirms what I have and brings what got lost on the way). And it KEEPS, in memory
    // ([Cdn]), what arrives sealed also for another device of the account (0.70.0): two apps open are
    // the CDN of each other. What it keeps it hands over inside an `item`, with who sent it.

    /** The other devices of my account (the acta's, as in «Your devices»), with their encryption key. */
    @Volatile var accountMembers: (suspend () -> List<LanSignals.Member>)? = null

    /**
     * THE DIRECT ROAD for the CDN (proxy-client 0.68.0: the CDN goes by the ladder too). Set by
     * [SealedSession], which keeps the direct road: whether a token has an open channel, and
     * sending a CDN message over it (false = there is none; it goes by the proxy).
     */
    interface CdnDirect { fun isOpen(token: String): Boolean; fun send(token: String, msg: JsonObject): Boolean }
    @Volatile var cdnDirect: CdnDirect? = null

    /** The token of [pubkey] with an open direct channel, if any. */
    private fun cdnDirectToken(pubkey: String): String? {
        val d = cdnDirect ?: return null
        return tokenPubkeys.entries.firstOrNull { Delegation.samePubkey(it.value, pubkey) && d.isOpen(it.key) }?.key
    }

    /** A CDN message to [token]: over its open direct channel if there is one, else through the proxy. */
    private fun cdnToToken(token: String, msg: JsonObject) {
        if (cdnDirect?.let { it.isOpen(token) && it.send(token, msg) } == true) return
        send(JsonObject(toTokens(listOf(token)) + ("message" to JsonPrimitive(msg.toString()))))
    }

    /**
     * What arrived over a DIRECT channel, before it reaches the app: a CDN message is the
     * transport's (handled here, true); anything else counts as received and is kept for my other
     * devices if it is also for them (false: on to the app).
     */
    fun cdnFromDirect(from: String, text: String?, bytes: ByteArray?, payload: JsonObject?): Boolean {
        val fpk = tokenPubkeys[from]
        if ((payload?.get("t") as? JsonPrimitive)?.content == CDN_TAG) { onCdn(from, fpk, payload!!); return true }
        if (accountMembers == null) return false
        if (text != null) { cdnNoteSeen(cdnHash(text), fpk); cdnKeepReceived(text, null, fpk) }
        else if (bytes != null) { cdnNoteSeen(cdnHash(bytes), fpk); cdnKeepReceived(null, bytes, fpk) }
        return false
    }

    private val cdnFoundAt = ConcurrentHashMap<String, Long>()
    /**
     * A device of my account just showed up nearby (its `hi` on the local network, sealed with its
     * key): ask it NOW what it keeps for me. Its `hi` repeats, so at most once a minute.
     */
    fun cdnAskFound(pub: String) {
        val members = accountMembers ?: return
        val me = myPublickey ?: return
        if (Delegation.samePubkey(pub, me)) return
        val k = Cdn.recipientKey(pub); val now = System.currentTimeMillis()
        val before = cdnFoundAt[k]
        if (before != null && now - before < 60_000) return
        cdnFoundAt[k] = now
        cdnScope.launch {
            runCatching { if (members().any { Delegation.samePubkey(it.pub, pub) }) cdnAsk(listOf(pub)) }
                .onFailure { emit(Event.Cdn("cdn-ask-failed", it.message ?: "")) }
        }
    }
    private val cdnScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    private val cdnSeen = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
    private val cdnAskSoon = ConcurrentHashMap.newKeySet<String>()

    private fun cdnNoteSeen(h: String, fromPubkey: String?) {
        synchronized(cdnSeen) {
            cdnSeen.add(h)
            if (cdnSeen.size > CDN_SEEN_MAX) cdnSeen.remove(cdnSeen.first())
        }
        val members = accountMembers ?: return
        if (fromPubkey.isNullOrEmpty() || !cdnAskSoon.add(fromPubkey)) return
        cdnScope.launch {
            kotlinx.coroutines.delay(CDN_CONFIRM_MS)
            cdnAskSoon.remove(fromPubkey)
            runCatching { if (members().any { Delegation.samePubkey(it.pub, fromPubkey) }) cdnAsk(listOf(fromPubkey)) }
                .onFailure { emit(Event.Cdn("cdn-ask-failed", it.message ?: "")) }
        }
    }

    /** A CDN control message by key: as text, live only (if that device is not there, nothing waits). */
    private fun cdnByPubkey(to: String, msg: JsonObject, toApp: String?) = send(buildJsonObject {
        put("to_publickey", buildJsonArray { add(JsonPrimitive(to)) })
        put("message", msg.toString())
        put("ephemeral", true)
        put("app", toApp ?: CDN_APP)
    })

    /** ASK the account's devices (or [pubs]) what they keep for me. */
    suspend fun cdnAsk(pubs: List<String>? = null) {
        val me = myPublickey ?: throw ProxyError("cdnAsk: identify first", "not-identified")
        val list = pubs ?: accountMembers?.invoke().orEmpty().map { it.pub }
        for (pub in list) {
            if (Delegation.samePubkey(pub, me)) continue
            val ask = buildJsonObject { put("t", CDN_TAG); put("op", "ask"); put("app", app?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull) }
            val t = cdnDirectToken(pub)
            if (t != null) cdnToToken(t, ask) else cdnByPubkey(pub, ask, app)
        }
    }

    /**
     * KEEP what arrived ([text] or [bytes], as it came) for the account's devices it is also sealed
     * for: only those whose encryption key is in the envelope's `wrap`, never for the one that sent
     * it. Behind the scenes: the message already reached the app.
     */
    private fun cdnKeepReceived(text: String?, bytes: ByteArray?, fromPubkey: String?) {
        val members = accountMembers ?: return
        if (fromPubkey.isNullOrEmpty()) return
        if ((text?.toByteArray(Charsets.UTF_8)?.size ?: bytes?.size ?: return) > Cdn.RELAY_MAX_BYTES) return
        val wrapped = (if (text != null) Cdn.sealedFor(text) else Cdn.sealedFor(bytes!!)) ?: return
        val ts = System.currentTimeMillis()
        cdnScope.launch {
            runCatching {
                val to = members().filter { !Delegation.samePubkey(it.pub, fromPubkey) && Cdn.wrapKeyOf(it.encPub) in wrapped }
                if (to.isEmpty()) return@launch
                val h = if (text != null) cdnHash(text) else cdnHash(bytes!!)
                for (m in to) cdnStore.put(Cdn.Kept(h, Cdn.recipientKey(m.pub), app, ts, text, bytes, fromPubkey))
            }.onFailure { emit(Event.Cdn("cdn-keep-failed", it.message ?: "")) }
        }
    }

    /**
     * Back to whoever asked, BY THE LADDER: to its token over the open direct channel or the proxy;
     * between two federated proxies there is no token: the direct channel with that key, or its key.
     */
    private fun cdnBack(from: String?, fromPubkey: String, msg: JsonObject, toApp: String?) {
        val t = from ?: cdnDirectToken(fromPubkey)
        if (t != null) cdnToToken(t, msg) else cdnByPubkey(fromPubkey, msg, toApp)
    }

    private val hashRe = Regex("^[0-9a-f]{32}$")
    private fun hashesOf(v: kotlinx.serialization.json.JsonElement?): List<String>? {
        val l = (v as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        if (l == null || l.size > CDN_MAX_HASHES || l.any { it == null || !hashRe.matches(it) }) return null
        return l.filterNotNull()
    }

    /**
     * What arrives from the CDN. `ask`: what I keep for whoever asks (the proxy says who, signed).
     * `offer`, only from a device of my account: `want` what I did not get, `have` what I did.
     * `reply`: what it has is forgotten, what it lacks is handed over. `item`: what another device of
     * my account kept for me, to the listeners with who sent it.
     */
    private fun onCdn(from: String?, fromPubkey: String?, msg: JsonObject) {
        if (fromPubkey.isNullOrEmpty()) { emit(Event.Cdn("cdn-no-sender", "")); return }
        val members = accountMembers ?: return
        val op = (msg["op"] as? JsonPrimitive)?.content
        cdnScope.launch {
            runCatching {
                when (op) {
                    "ask" -> {
                        val askApp = (msg["app"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        cdnStore.list(Cdn.recipientKey(fromPubkey), askApp).chunked(CDN_MAX_HASHES).forEach { hs ->
                            cdnBack(from, fromPubkey, buildJsonObject {
                                put("t", CDN_TAG); put("op", "offer")
                                put("h", buildJsonArray { hs.forEach { add(JsonPrimitive(it)) } })
                            }, askApp)
                        }
                    }
                    "offer" -> {
                        val hashes = hashesOf(msg["h"]) ?: run { emit(Event.Cdn("cdn-bad-offer", "")); return@launch }
                        if (members().none { Delegation.samePubkey(it.pub, fromPubkey) }) { emit(Event.Cdn("cdn-not-my-device", "")); return@launch }
                        val (have, want) = synchronized(cdnSeen) { hashes.partition { it in cdnSeen } }
                        cdnBack(from, fromPubkey, buildJsonObject {
                            put("t", CDN_TAG); put("op", "reply")
                            put("want", buildJsonArray { want.forEach { add(JsonPrimitive(it)) } })
                            put("have", buildJsonArray { have.forEach { add(JsonPrimitive(it)) } })
                        }, app)
                    }
                    "reply" -> {
                        val want = hashesOf(msg["want"]); val have = hashesOf(msg["have"])
                        if (want == null || have == null) { emit(Event.Cdn("cdn-bad-reply", "")); return@launch }
                        val to = Cdn.recipientKey(fromPubkey)
                        cdnStore.drop(to, have)
                        for (h in want) {
                            val k = cdnStore.get(to, h) ?: continue
                            cdnBack(from, fromPubkey, buildJsonObject {
                                put("t", CDN_TAG); put("op", "item"); put("from", k.from)
                                put("app", k.app?.let { JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
                                if (k.text != null) put("w", k.text) else put("b", BleWire.b64u(k.bytes!!))
                            }, k.app)
                        }
                    }
                    "item" -> {
                        if (members().none { Delegation.samePubkey(it.pub, fromPubkey) }) { emit(Event.Cdn("cdn-not-my-device", "")); return@launch }
                        val sender = (msg["from"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        val w = (msg["w"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        val b = (msg["b"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        if (sender.isNullOrEmpty() || (w == null && b == null)) { emit(Event.Cdn("cdn-bad-item", "")); return@launch }
                        val bytes = b?.let { runCatching { BleWire.unb64u(it) }.getOrNull() ?: run { emit(Event.Cdn("cdn-bad-item", "")); return@launch } }
                        val h = if (w != null) cdnHash(w) else cdnHash(bytes!!)
                        val fresh = synchronized(cdnSeen) {
                            cdnSeen.add(h).also { if (cdnSeen.size > CDN_SEEN_MAX) cdnSeen.remove(cdnSeen.first()) }
                        }
                        if (!fresh) return@launch
                        val inc = if (w != null) {
                            val payload = try { json.parseToJsonElement(w) as? JsonObject } catch (_: Exception) { null }
                                ?: run { emit(Event.Cdn("cdn-bad-item", "")); return@launch }
                            Incoming(null, sender, payload, queued = true, via = "cdn")
                        } else {
                            try { incomingPackage(null, sender, bytes!!, queued = true, via = "cdn") } catch (e: BinPack.BadPack) { emit(Event.Undecodable(e.code, e.message ?: "")); null }
                                ?: return@launch
                        }
                        listeners.forEach { runCatching { it(inc) } }
                    }
                    else -> emit(Event.Cdn("cdn-unknown-op", op ?: ""))
                }
            }.onFailure { emit(Event.Cdn("cdn-failed", it.message ?: "")) }
        }
    }

    // ---------- the greeting ----------

    fun helloTo(to: String) {
        val me = myPublickey ?: throw ProxyError("helloTo: identify first", "not-identified")
        if (to == token) return
        helloSent.add(to)
        sendTo(listOf(to), buildJsonObject {
            put("t", HELLO_TAG); put("publickey", me)
            put("speaks", buildJsonArray { SPEAKS.forEach { add(JsonPrimitive(it)) } })
        })
    }

    /**
     * WHERE IS THIS KEY CONNECTED (`locate` of the JS client): greets it by its key, live only
     * (`ephemeral`: not queued, not rung) and asking for an answer (`ask`), and waits for the
     * token it answers from. With [app], only that app's connection. null if it did not answer in
     * [timeoutMs] (not connected, or an old client that already greeted and does not answer).
     * It is what lets send BY TOKEN — live, able to go up to a direct road — to someone known only
     * by their key.
     */
    suspend fun locate(pubkey: String, app: String? = null, timeoutMs: Long = 6000): String? {
        val me = myPublickey ?: throw ProxyError("locate: identify first — a greeting with no identity says nothing", "not-identified")
        val d = CompletableDeferred<String>()
        val off = onEvent { e -> if (e is Event.PeerIdentity && Delegation.samePubkey(e.publickey, pubkey)) d.complete(e.token) }
        try {
            send(buildJsonObject {
                put("to_publickey", buildJsonArray { add(JsonPrimitive(pubkey)) })
                put("message", buildJsonObject {
                    put("t", HELLO_TAG); put("publickey", me)
                    put("speaks", buildJsonArray { SPEAKS.forEach { add(JsonPrimitive(it)) } })
                    put("ask", true)
                }.toString())
                put("ephemeral", true)
                if (app != null) put("app", app)
            })
            return withTimeoutOrNull(timeoutMs) { d.await() }
        } finally { off() }
    }

    private val tokenSpeaks = ConcurrentHashMap<String, Set<String>>()

    /** Whether the connection behind [token] said it understands [feature] in its greeting; null: it has not greeted. */
    fun speaks(token: String, feature: String = "binary"): Boolean? = tokenSpeaks[token]?.contains(feature)

    /** Whose this token is, if someone said it. */
    fun pubkeyOfToken(t: String): String? = tokenPubkeys[t]

    // ---- the direct road for a BARE connection (0.28.0) ----
    //
    // The transport always prefers the most direct road (CLAUDE.md, 2026-09-03): WebRTC direct,
    // WebRTC through TURN, and the proxy last. [SealedSession] has this for its own; a connection
    // used on its own (the terminal's, which carries [RemoteAgent] sessions) gets it here, the same
    // way: plug the road in, send BY TOKEN, and the first message opens the channel underneath.

    /**
     * Plugs in the direct road (`dotrino-webrtc`). What [sendToOrUpgrade] sends by token prefers an
     * open channel; what arrives through one is delivered like a proxy message.
     */
    fun useDirect(d: DirectTransport) {
        direct = d
        d.bind(
            selfToken = { token },
            signalSend = { to, msg ->
                // A member on this network gets its signals by UDP; the rest, through the proxy.
                if (lan?.sendSignal(to, msg) != true) runCatching { sendTo(listOf(to), msg) }
            },
            deliver = { from, text ->
                traffic.peer(true, d.route(from) ?: "webrtc", from, pubkeyOfToken(from), utf8Length(text))
                val payload = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return@bind
                val inc = Incoming(from, pubkeyOfToken(from), payload, via = directVia(d.route(from)))
                listeners.forEach { runCatching { it(inc) } }
            },
            deliverBinary = { from, bytes ->
                traffic.peer(true, d.route(from) ?: "webrtc", from, pubkeyOfToken(from), bytes.size)
                val inc = try { incomingPackage(from, pubkeyOfToken(from), bytes, via = directVia(d.route(from))) }
                    catch (e: BinPack.BadPack) { emit(Event.Undecodable(e.code, e.message ?: "")); null } ?: return@bind
                listeners.forEach { runCatching { it(inc) } }
            },
        )
    }

    /** Whether a direct road is plugged in. */
    val hasDirect: Boolean get() = direct != null

    /** Where [token] goes NOW (`direct` / `turn` / `webrtc` / `connecting` / `failed`), or null: the proxy. */
    fun routeOf(token: String): String? = direct?.route(token)

    /**
     * To ONE token by the best road there is NOW: the open channel, or the proxy — and, knowing
     * whose the token is, a dead token (they restarted) sends the same thing by pubkey, to the
     * queue. Then it tries to go direct for the next one, without waiting for anybody. The
     * `sendToOrQueue` of the JS client.
     */
    fun sendToOrUpgrade(token: String, payload: JsonObject, peerPubkey: String? = null) =
        sendToOrUpgrade(token, BinPack.pack(payload), peerPubkey)

    /** The same with a package already made (a binary sealed envelope). */
    fun sendToOrUpgrade(token: String, body: ByteArray, peerPubkey: String? = null) {
        val d = direct
        if (d != null && d.sendBinary(token, body)) {
            traffic.peer(false, d.route(token) ?: "webrtc", token, peerPubkey ?: pubkeyOfToken(token), body.size)
            return
        }
        // A bare connection does not split in parts nor has a mailbox: more than one part needs
        // the direct channel open first, or a [SealedSession] (which goes in parts by the proxy).
        if (body.size > Mailbox.PROXY_PART_BYTES) { d?.upgrade(token); throw Mailbox.MailboxError("${body.size} bytes: a bare connection does not split in parts; use a SealedSession, or open the direct channel first", "needs-direct-or-config") }
        if (peerPubkey != null) sendToOrElse(token, body) { runCatching { sendByPubkey(peerPubkey, body, toApp = app) } }
        else sendTo(listOf(token), body)
        d?.upgrade(token)
    }

    /**
     * TURN for the direct road: the PROFILE'S ([ProfileTransport.Turn] over [source], usually a
     * [ProfileTransport.VaultSource]), renewed by itself until [close]. Call after [identifyAs];
     * without a direct road it does nothing. There is no public TURN any more (transport design §1).
     */
    fun enableTurn(source: ProfileTransport.Source, onWarn: (String, Throwable?) -> Unit = { _, _ -> }) {
        val d = direct ?: return
        turn?.stop()
        turn = ProfileTransport.Turn(source, turnScope, onWarn).also { it.start(d) }
    }
    /**
     * THE PROFILE'S TURN, the short way: a [ProfileTransport.VaultSource] over this same connection
     * (identify it first). False if this phone is not paired with a vault: no TURN, direct only.
     */
    fun enableTurn(profile: Profile, onWarn: (String, Throwable?) -> Unit = { _, _ -> }): Boolean {
        val vault = profile.vaultClient(this, "turn") ?: return false
        enableTurn(ProfileTransport.VaultSource(vault, who = profile.vault?.deviceId ?: "device"), onWarn)
        return true
    }
    private val turnScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    @Volatile private var turn: ProfileTransport.Turn? = null

    /**
     * A BARE connection shows its traffic in the topbar too (0.27.0), with the road each token goes
     * by (0.28.0: [useDirect]). The app registers [statsSource] with [DotrinoNetwork] once it is
     * identified, and unregisters it when it closes — [SealedSession] does that by itself for its own.
     */
    fun networkStats(): NetworkStats {
        val (proxy, peers) = traffic.snapshot({ routeOf(it) }, { pubkeyOfToken(it) })
        return NetworkStats(url, app, node, token, !ended.isCompleted && token != null, traffic.since, proxy, peers)
    }
    /** The same object every time, so it can be unregistered. */
    val statsSource: DotrinoNetwork.Source = DotrinoNetwork.Source { networkStats() }

    private fun onHello(from: String, msg: JsonObject) {
        val pk = (msg["publickey"] as? JsonPrimitive)?.content?.takeIf { it.isNotEmpty() } ?: return
        val before = tokenPubkeys[from]
        // A TOKEN DOES NOT CHANGE OWNER: a second greeting with another identity is an attempt
        // to get sealed to someone else. The first one stands.
        if (before != null && !Delegation.samePubkey(before, pk)) return
        tokenPubkeys[from] = pk
        tokenSpeaks[from] = (msg["speaks"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }.take(32).toSet()
        // Once, so it does not bounce forever; unless it asks (`ask`, from `locate` of the JS client
        // ≥ 0.50.0): whoever looks for where I am needs the answer even if I had greeted it before.
        // The answer carries no `ask`, so it does not bounce either.
        val asks = (msg["ask"] as? JsonPrimitive)?.content == "true"
        if ((from !in helloSent || asks) && myPublickey != null) runCatching { helloTo(from) }
        emit(Event.PeerIdentity(from, pk))
    }

    // ---------- by token and in channels ----------

    /** A message to connection tokens, `{ to, message }` like `_proxySendOne` of the JS client. */
    fun sendTo(tokens: List<String>, payload: JsonObject) = sendPayload(toTokens(tokens), payload)

    /** The same with a package already made (a binary sealed envelope). */
    fun sendTo(tokens: List<String>, body: ByteArray) = sendBinary(toTokens(tokens), body)

    private fun toTokens(tokens: List<String>) = buildJsonObject { put("to", buildJsonArray { tokens.forEach { add(JsonPrimitive(it)) } }) }

    // What went to a token and waits to know if that token still exists (see [sendToOrElse]).
    private val tokenWatch = java.util.concurrent.ConcurrentHashMap<String, Triple<String, Long, () -> Unit>>()

    /**
     * [sendTo] for ONE token, but a dead token does not swallow the message. A token is a
     * connection: when the other side restarts its app it stops existing, and the proxy answers
     * `message_sent` with it in `failed` (it only answers when something fails). Then [onGone]
     * runs — the caller sends the same thing by pubkey, to the queue — and `PeerGone` is emitted
     * so nobody keeps writing there. The same as `sendSealedTo` in `@dotrino/proxy-client` 0.26.
     */
    fun sendToOrElse(token: String, payload: JsonObject, onGone: () -> Unit) = sendToOrElse(token, BinPack.pack(payload), onGone)

    /** The same with a package already made (a binary sealed envelope). */
    fun sendToOrElse(token: String, body: ByteArray, onGone: () -> Unit) {
        val now = System.currentTimeMillis()
        tokenWatch.entries.removeIf { now - it.value.second > 15_000 }
        val id = "msg_${nextId.getAndIncrement()}"
        tokenWatch[id] = Triple(token, now, onGone)
        try {
            sendBinary(buildJsonObject {
                put("to", buildJsonArray { add(JsonPrimitive(token)) })
                put("id", id)
            }, body)
        } catch (e: Exception) { tokenWatch.remove(id); throw e }
    }

    /**
     * `buildSignedChannel`: the channel entry is signed by the TRANSPORT key of this app
     * (`proxy-client`'s own keypair), not by the identity.
     */
    private suspend fun signedChannel(name: String, transport: DeviceKeys): JsonObject {
        val data = buildJsonObject { put("name", name); put("publickey", transport.publickey) }
        return buildJsonObject { put("data", data); put("signature", transport.sign(Canonical.stringify(data))) }
    }

    suspend fun publish(channel: String, transport: DeviceKeys) {
        request(buildJsonObject { put("type", "publish"); put("channel", signedChannel(channel, transport)) })
    }

    suspend fun unpublish(channel: String, transport: DeviceKeys) {
        request(buildJsonObject { put("type", "unpublish"); put("channel", signedChannel(channel, transport)) })
    }

    // ---------- encryption keys ----------

    private val encPubs = ConcurrentHashMap<String, String>()

    /**
     * ANNOUNCE MY ENCRYPTION KEY: a short statement signed by the identity I identified as;
     * the proxy keeps it and hands it to whoever asks, who checks the signature. The proxy is
     * the mailbox, not the authority (`encpub.js` of the JS client).
     */
    suspend fun announceEncPub(publickey: String, encPub: String, sign: suspend (JsonObject) -> String) {
        val data = buildJsonObject {
            put("v", 1); put("op", "encpub"); put("aud", "dotrino:encpub")
            put("publickey", publickey); put("encpub", encPub); put("ts", System.currentTimeMillis())
        }
        request(buildJsonObject { put("type", "encpub"); put("data", data); put("signature", sign(data)) })
        encPubs[publickey] = encPub
    }

    /**
     * THE ENCRYPTION KEY OF AN IDENTITY, verified against that identity — or it throws with
     * `no-encpub`, `encpub-unverified` or `no-encpub-support`. Never null, never «send anyway».
     */
    suspend fun encPubOf(publickey: String): String {
        encPubs[publickey]?.let { return it }
        caps?.let { if ("encpub" !in it) throw ProxyError("this proxy does not serve encryption keys", "no-encpub-support") }
        val res = request(buildJsonObject {
            put("type", "enc-lookup"); put("publickeys", buildJsonArray { add(JsonPrimitive(publickey)) })
        })
        val statement = (res["keys"] as? kotlinx.serialization.json.JsonArray).orEmpty()
            .mapNotNull { it as? JsonObject }
            .firstOrNull { Delegation.samePubkey((it["data"] as? JsonObject)?.get("publickey")?.jsonPrimitive?.content, publickey) }
            ?: throw ProxyError("no encryption key announced for that identity", "no-encpub")
        val encPub = readEncPubStatement(statement, publickey)
        encPubs[publickey] = encPub
        return encPub
    }

    private fun readEncPubStatement(statement: JsonObject, publickey: String): String {
        val data = statement["data"] as? JsonObject ?: throw ProxyError("encpub statement: malformed", "encpub-unverified")
        val sig = (statement["signature"] as? JsonPrimitive)?.content ?: throw ProxyError("encpub statement: malformed", "encpub-unverified")
        fun f(k: String) = (data[k] as? JsonPrimitive)?.content
        if (f("v") != "1" || f("op") != "encpub") throw ProxyError("encpub statement: not an announcement", "encpub-unverified")
        if (f("aud") != "dotrino:encpub") throw ProxyError("encpub statement: wrong audience", "encpub-unverified")
        if (!Delegation.samePubkey(f("publickey"), publickey)) throw ProxyError("encpub statement: announces another identity", "encpub-unverified")
        val encPub = f("encpub") ?: throw ProxyError("encpub statement: no key", "encpub-unverified")
        val jwk = runCatching { json.parseToJsonElement(encPub) as? JsonObject }.getOrNull()
        if (jwk?.get("kty")?.jsonPrimitive?.content != "EC" || jwk["crv"]?.jsonPrimitive?.content != "P-256") {
            throw ProxyError("encpub statement: not a P-256 public JWK", "encpub-unverified")
        }
        if (!Crypto.verify(f("publickey")!!, data, sig)) {
            throw ProxyError("encpub statement: bad signature — the key is not bound to that identity", "encpub-unverified")
        }
        return encPub
    }

    /**
     * The same, signed by whoever this connection identified as (a PROFILE signs through its
     * own policy): the proxy rings this phone when something is queued for that identity.
     * [account]: the phone's local id of that profile; it comes back in the ring (`account`), so a
     * phone with several accounts knows which one got the message (proxy ≥ 1.15.0).
     */
    suspend fun registerPushTokenAs(publickey: String, fcmToken: String, account: String? = null, sign: suspend (JsonObject) -> String) {
        val sub = buildJsonObject { put("kind", "fcm"); put("token", fcmToken); if (account != null) put("account", account) }.toString()
        val data = buildJsonObject {
            put("op", "push-subscribe"); put("publickey", publickey); put("subscription", sub)
            put("ts", System.currentTimeMillis())
            if (app != null) put("app", app)   // inside what is signed: which app gets the ring
        }
        request(buildJsonObject { put("type", "push-subscribe"); put("data", data); put("signature", sign(data)) })
    }

    /**
     * `push-prune`: this phone's push token says which identities it STILL has, and the proxy
     * drops its other subscriptions (of this app). It is how an account that was removed stops
     * ringing: its key went with it, so nothing can sign a `push-unsubscribe` any more. Not
     * signed — knowing the token is what allows it, and all it does is stop ringing that token.
     * Returns how many subscriptions the proxy dropped.
     */
    suspend fun prunePush(fcmToken: String, keep: List<String>): Int {
        val res = request(buildJsonObject {
            put("type", "push-prune"); put("target", fcmToken)
            put("keep", JsonArray(keep.map { JsonPrimitive(it) }))
            if (app != null) put("app", app)
        })
        if (res["type"]?.jsonPrimitive?.content != "push-pruned") {
            throw ProxyError(res["error"]?.jsonPrimitive?.content ?: "the proxy did not prune", res["code"]?.jsonPrimitive?.content ?: "push-prune-failed")
        }
        return res["removed"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
    }

    /** Registers this phone's FCM token under my key: the proxy rings it when something is queued for me. */
    suspend fun registerPushToken(keys: DeviceKeys, fcmToken: String) {
        val sub = buildJsonObject { put("kind", "fcm"); put("token", fcmToken) }.toString()
        val data = buildJsonObject {
            put("op", "push-subscribe"); put("publickey", keys.publickey); put("subscription", sub)
            put("ts", System.currentTimeMillis())
            if (app != null) put("app", app)
        }
        request(buildJsonObject {
            put("type", "push-subscribe"); put("data", data); put("signature", keys.sign(Canonical.stringify(data)))
        })
    }

    /**
     * A directed message to a key, as its package in a binary frame. [quiet]: it is queued the
     * same, but the proxy does not ring their phone — for what can wait until they open the app
     * (presence, an ack).
     */
/**
     * The account's latest records the proxy keeps (`acta-get`, websocket-proxy ≥ 1.10.0), newer
     * than [sinceSeq]. Not trusted as they come: the caller verifies them ([Acta.verify]).
     */
    suspend fun getActas(profileId: String, sinceSeq: Long? = null): List<JsonObject> {
        caps?.let { if ("acta-cache" !in it) throw ProxyError("this proxy does not keep records", "no-acta-cache") }
        val res = request(buildJsonObject { put("type", "acta-get"); put("profileId", profileId); if (sinceSeq != null) put("sinceSeq", sinceSeq) })
        return (res["actas"] as? kotlinx.serialization.json.JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    }

        fun sendByPubkey(to: String, payload: JsonObject, quiet: Boolean = false, toApp: String? = null, ephemeral: Boolean = false) =
        sendByPubkey(to, BinPack.pack(payload), quiet, toApp, ephemeral)

    /**
     * The same with a package already made (a binary sealed envelope). [ring]: the sealed subject the
     * proxy copies into the ring ([RingMark.seal]); one older than 1.18.0 ignores it.
     */
    fun sendByPubkey(to: String, body: ByteArray, quiet: Boolean = false, toApp: String? = null, ephemeral: Boolean = false, ring: JsonObject? = null) {
        sendBinary(buildJsonObject {
            put("to_publickey", buildJsonArray { add(JsonPrimitive(to)) })
            if (quiet) put("quiet", true)
            // REAL TIME only: if they are not connected it is neither queued nor rung (a presence probe).
            if (ephemeral) put("ephemeral", true)
            // WHICH app of theirs it is for: the proxy rings and hands it only to that app.
            if (toApp != null) put("app", toApp)
            if (ring != null && !quiet && !ephemeral) put("ring", ring)
        }, body)
    }


    // ---------- the short code people read out ("give me your code") ----------

    data class PairingCode(val code: String, val expiresAt: Long)

    /**
     * `requestPairingCode`: 6 characters that point to THIS connection, expire in minutes
     * and burn when used. What a person reads out, types or scans — the token is too long.
     */
    suspend fun requestPairingCode(ttlMs: Long? = null): PairingCode {
        val res = request(buildJsonObject { put("type", "pair-code"); if (ttlMs != null) put("ttlMs", ttlMs) })
        val code = res["code"]?.jsonPrimitive?.content ?: throw ProxyError("pair-code: no code in the answer", "pair-code-failed")
        return PairingCode(code, res["expiresAt"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L)
    }

    /**
     * `redeemPairingCode`: the connection behind someone's code (its token), on whatever
     * proxy. It does NOT say whose it is — ask with [helloTo] and wait for [Event.PeerIdentity].
     * Throws `pair-invalid` when the code is not valid (typo, expired, used).
     */
    suspend fun redeemPairingCode(code: String): String {
        val res = request(buildJsonObject { put("type", "pair-redeem"); put("code", code) })
        val instance = res["instance"]?.jsonPrimitive?.content
        if (res["ok"]?.jsonPrimitive?.content != "true" || instance == null) {
            throw ProxyError(res["error"]?.jsonPrimitive?.content ?: "that code is not valid", "pair-invalid")
        }
        return instance
    }
}
