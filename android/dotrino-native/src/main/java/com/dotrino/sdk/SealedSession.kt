package com.dotrino.sdk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A connection to the proxy that STAYS UP and where EVERYTHING GOES SEALED — and binary: a
 * binary sealed envelope ([IdentitySealing.sealBinary]) in a binary frame. The native
 * counterpart of `WebSocketProxyClient` with `requireSealed: true` and `identitySealing`.
 *
 *  - reconnects by itself, re-identifies as the profile and re-announces its encryption
 *    key (signed) every time: a dropped socket never leaves the app deaf in silence;
 *  - after [FAILS_BEFORE_FAILOVER] failures in a row on one proxy it moves to the next of
 *    [urls] (they are federated: contacts on another node are still reachable);
 *  - what arrives UNSEALED is dropped and reported (`onWarn`), in both directions: sealing
 *    only on the way out would let anyone push a forged payload in;
 *  - what arrives sealed comes with `senderEncPub`, the key that sealed it: the app checks
 *    it against the contact it claims to be.
 *
 * Choosing the road (by token = live and the only road that can go direct; by pubkey = the
 * proxy's offline queue) is the caller's decision, as in the JS client.
 */
class SealedSession(
    private val urls: List<String>,
    private val profile: Profile,
    private val app: String,
) {
    companion object {
        const val FAILS_BEFORE_FAILOVER = 3
        /** `DEFAULT_ICE_SERVERS` of the JS client. */
        val DEFAULT_STUN = listOf(
            DirectTransport.IceServer(listOf("stun:stun.l.google.com:19302")),
            DirectTransport.IceServer(listOf("stun:stun1.l.google.com:19302")),
            DirectTransport.IceServer(listOf("stun:global.stun.twilio.com:3478")),
        )
        private const val MAX_BACKOFF_MS = 30_000L
        /** A sealed part over the direct channel: `DIRECT_PART_BYTES` of `parts.js`, so that sealed it stays under 64 KiB. */
        const val DIRECT_PART_BYTES = 48 * 1024
        /** What went through the mailbox is kept this long, to resend it if the receiver cannot download it. */
        private const val BIG_KEEP_MS = 60 * 60 * 1000L
    }

    class SessionError(message: String, val code: String) : Exception(message)

    /** A sealed message, opened. [fromPubkey] is who the proxy or the greeting says it is — trust it only after checking [senderEncPub]. */
    data class Message(
        val fromToken: String?,
        val fromPubkey: String?,
        val payload: JsonObject,
        val senderEncPub: String,
        val queued: Boolean,
        val queuedAt: Long?,
        /** It came through the sender's mailbox (§4 of the transport design), already checked. */
        val viaMailbox: Boolean = false,
        /** The queue's acknowledgement: whoever finishes with the message later holds it ([Arrivals.track]). */
        val ack: ProxyConnection.QueueAck? = null,
    )

    /**
     * A big message on its way, in parts (`incoming` of proxy-client): [got] of [of] parts.
     * [done] just before its [Message]; [failed] if it stopped halfway or a part was bad. Who it
     * is from is as trustworthy as a [Message]'s: check [senderEncPub] (`Friends.sender`).
     */
    data class Arriving(
        val fromToken: String?,
        val fromPubkey: String?,
        val senderEncPub: String,
        val id: String,
        val got: Int,
        val of: Int,
        val done: Boolean = false,
        val failed: Boolean = false,
        /**
         * The road it comes by (owner, 2026-12-16: «a bubble that explains what is going on with the
         * file, why it does not arrive or how it is arriving»): `proxy`, `webrtc`, `bluetooth`, `cdn`,
         * `tunnel` (the sender's tunnel) or `mailbox` (the profile's S3 mailbox).
         */
        val via: String = "proxy",
        /** Why it failed: `mailbox-stalled`, `mailbox-fetch-failed` (with [status]), `mailbox-bad-content`, `parts-incomplete`, `bad-part`… */
        val code: String? = null,
        val status: Int? = null,
        /** The sender was told and resends it by the next step: the chat keeps waiting. */
        val retrying: Boolean = false,
        /** Parts stopped coming and the missing ones were asked for: which ask (1 to 3). */
        val asking: Int = 0,
    )

    /** `connecting` | `online` | `offline` | `closed`; [url] is the proxy in use. */
    data class Status(val state: String, val url: String, val reason: String? = null)

    val sealing = IdentitySealing(profile, app)
    /** The traffic of this session, across reconnections (the topbar shows it). */
    private val traffic = TrafficStats()
    private val statsSource = DotrinoNetwork.Source { networkStats() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var conn: ProxyConnection? = null

    private val openingNow = java.util.concurrent.atomic.AtomicInteger(0)
    /**
     * HOW MANY ARRIVED AND ARE STILL BEING OPENED (owner, 2026-12-22: «las notificaciones se las
     * come»). Opening an envelope asks the identity app, which on a phone just woken takes seconds:
     * the app does not know of the message yet, so «nothing came» is only true with this at zero.
     */
    val opening: Int get() = openingNow.get()
    /** How many times this session got online: it moves when a NEW connection is up. */
    @Volatile var connections: Int = 0; private set
    /** When the last of them came up (0 = none yet). */
    @Volatile var onlineAt: Long = 0; private set
    /** The federated proxies of this session, and when each one was last connected to. */
    val proxies: Int get() = urls.distinct().size
    private val openedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    fun openedSince(since: Long): Int = openedAt.values.count { it >= since }
    /** What the proxy brought, so a ring knows if what rang is already here ([RingWait]). */
    val came = RingArrivals()
    private val notOpened = java.util.concurrent.atomic.AtomicInteger(0)
    /** Arrived and could not be opened because the keys did not answer: the proxy still has them, if they came from its queue. */
    val unopened: Int get() = notOpened.get()

    /**
     * THE ACCOUNT'S CDN (`@dotrino/proxy-client` docs/cdn-de-la-cuenta.md): my other devices, with
     * their encryption key. With them, every connection asks them on identifying what they keep for
     * me (the terminal, the vault, another app open), and what never arrived comes now; and it keeps,
     * while it lives, what arrives also for them. The messenger passes [Friends.ownDevices].
     */
    @Volatile var accountMembers: (suspend () -> List<LanSignals.Member>)? = null

    /**
     * DO YOU ALREADY HAVE THIS MESSAGE? (`hasMessage` of proxy-client 0.71.0). Asked before downloading
     * a file from the mailbox whose notice carries the message's id ([Arriving.id]): the sender resends
     * until it is acknowledged, and each resend used to be downloaded whole, with its «receiving…», to be
     * dropped at the end as a repeat (the owner's «ghost file», 2026-12-13). True: nothing is downloaded
     * and nothing is delivered; the app sends the receipt. Check who it is from with `Friends.sender`.
     */
    @Volatile var hasMessage: (suspend (Arriving) -> Boolean)? = null
    /**
     * What this phone keeps for the other devices of its account (the account's CDN), ONE for every
     * reconnection: in memory until [keepCdnIn] puts it on disk. Before, each connection had its own
     * and a reconnection forgot it.
     */
    @Volatile private var cdnStore = Cdn.Store()

    /** Keeps the account's CDN in [dir], so it survives closing the app. Call it before [start]. */
    fun keepCdnIn(dir: java.io.File) { cdnStore = Cdn.Store(dir = dir) }

    /** The queue's acknowledgements of the parts, until the message is whole. */
    private val partAcks = java.util.concurrent.ConcurrentHashMap<String, MutableList<ProxyConnection.QueueAck>>()
    /** What is being downloaded from the mailbox now, by `<who sealed>|<message id>`. */
    private val fetching = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * A STEP THAT FAILED IS SAID, NEVER SWALLOWED (owner, 2026-12-15: «solamente si al fallar subiera
     * de escalón y no fallara silenciosamente»). `transport_step_failed`: a step (the mailbox) did
     * not work and the message went on by the next one (`remote`: the receiver could not download
     * it). `send_failed`: no step was left. Same names as the `error` events of proxy-client.
     */
    data class SendProblem(val type: String, val id: String?, val to: String?, val step: String?, val code: String, val remote: Boolean = false)
    private val problemListeners = CopyOnWriteArrayList<(SendProblem) -> Unit>()
    fun onSendProblem(l: (SendProblem) -> Unit): () -> Unit { problemListeners.add(l); return { problemListeners.remove(l) } }
    private fun problem(p: SendProblem) {
        onWarn("${p.type}: ${p.step ?: "-"} to ${p.to?.take(12) ?: "-"} (${p.code})", null)
        problemListeners.forEach { runCatching { it(p) } }
    }

    /** This instance: goes in the notice and comes back with the «could not download it». */
    private val instanceId = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    /** What went through the mailbox, kept an hour to resend it if the receiver cannot download it. */
    private class BigSent(val pubkey: String, val token: String?, val payload: JsonObject, val keys: List<String>, val size: Int, val at: Long)
    private val bigSent = java.util.concurrent.ConcurrentHashMap<String, BigSent>()

    /** Ask my devices again (e.g. when the app comes back to the foreground). */
    suspend fun cdnAsk() { conn?.cdnAsk() }
    @Volatile private var closed = false
    private var loop: Job? = null
    @Volatile private var urlIndex = 0
    /** It went to another proxy only to look ([reconnect]): if that one does not answer, back at once. */
    @Volatile private var looking = false

    /** Big messages arrive in parts (`parts.js`): rejoined here, before the app sees them. */
    private val parts = MessageParts()
    /** What went out in parts, to resend what is asked for (`__dotrino_parts_ask`). */
    private val sentParts = SentParts()
    private val messageListeners = CopyOnWriteArrayList<(Message) -> Unit>()
    private val statusListeners = CopyOnWriteArrayList<(Status) -> Unit>()
    private val eventListeners = CopyOnWriteArrayList<(ProxyConnection.Event) -> Unit>()
    private val onlineListeners = CopyOnWriteArrayList<() -> Unit>()

    var onWarn: (String, Throwable?) -> Unit = { _, _ -> }

    @Volatile private var direct: DirectTransport? = null
    @Volatile private var lan: LanSignals? = null
    @Volatile private var pushToken: String? = null

    /** THE PROFILE'S TRANSPORT ([ProfileTransport.Source]): TURN for the direct road and the mailbox. Without it, only STUN, and what passes 768 KB needs a direct channel. */
    @Volatile private var transport: ProfileTransport.Source? = null
    @Volatile private var turn: ProfileTransport.Turn? = null
    /** HTTP for the mailbox; swappable in the tests. */
    internal var http: ProfileTransport.Http = ProfileTransport.defaultHttp

    /**
     * Plugs in the profile's transport — usually [ProfileTransport.VaultSource] over the account's
     * [VaultClient]. The `transport` option of the JS client. From then on the direct road uses
     * the profile's TURN, and what passes 768 KB without a channel goes through the mailbox.
     */
    fun setTransport(t: ProfileTransport.Source?) {
        turn?.stop()
        transport = t
        turn = t?.let { ProfileTransport.Turn(it, scope, onWarn) }
        if (conn != null) direct?.let { d -> turn?.start(d) }
    }

    /**
     * THE PROFILE'S TRANSPORT, the short way: the drawer `transport` of this profile's vault, asked
     * over this same session (whichever connection it has now). False if this phone is not paired
     * with a vault: then only STUN, and what passes 768 KB needs a direct channel. Every device of
     * the account gets the drawer (no permission, 2026-12-07).
     */
    fun useProfileTransport(): Boolean {
        val link = profile.vault ?: return false
        val who = link.deviceId.ifEmpty { "device" }
        setTransport(object : ProfileTransport.Source {
            private var at: ProxyConnection? = null
            private var src: ProfileTransport.VaultSource? = null
            @Synchronized private fun current(): ProfileTransport.VaultSource {
                val c = conn ?: throw ProfileTransport.TransportError("transport: the session is not connected", "offline")
                src?.takeIf { at === c }?.let { return it }
                val vault = profile.vaultClient(c, "transport")
                    ?: throw ProfileTransport.TransportError("transport: this phone is not paired with a vault", "no-vault")
                return ProfileTransport.VaultSource(vault, who).also { src = it; at = c }
            }
            override suspend fun ice() = current().ice()
            override suspend fun mailbox() = current().mailbox()
        })
        return true
    }

    /**
     * THE ACCOUNT'S RECORD, up to date from the vault over this session ([PhoneIdentity.catchUp] is
     * the [update] of an app). What [Friends.catchUp] wants. Null when this phone has no vault: its
     * record is the one it holds.
     */
    suspend fun recordFromVault(update: suspend (Profile, ProxyConnection) -> Profile): JsonObject? {
        if (profile.vault == null) return null
        val c = conn ?: throw ActaSync.ActaSyncError("the session is not connected", "offline")
        return update(newest, c).also { newest = it }.acta
    }
    /** My profile with the last record the vault gave: the next ask starts from it. */
    @Volatile private var newest: Profile = profile

    /** The last TURN problem (a code), or null: for the network sheet. */
    val turnError: String? get() = turn?.lastError

    /**
     * This phone's push token (FCM). Registered under the profile after EVERY identify (tokens
     * rotate, and a proxy change forgets them): the proxy rings the phone — a ring with no
     * content — when a message is queued for this identity while the app is closed.
     */
    fun setPushToken(token: String) {
        pushToken = token
        conn?.let { c -> scope.launch { registerPush(c) } }
    }

    private suspend fun registerPush(c: ProxyConnection) {
        val t = pushToken ?: return
        try { c.registerPushTokenAs(profile.publickey, t, profile.pid) { profile.signData(it) } }
        catch (e: Exception) { onWarn("could not register the push token", e) }
    }

    /**
     * Plugs in the DIRECT ROAD (WebRTC, module `dotrino-webrtc`). From then on, what goes by
     * token prefers an open channel, and the first message to someone opens one underneath.
     * The profile's TURN ([setTransport]) is asked after every identify.
     */
    fun useDirect(d: DirectTransport) {
        direct = d
        d.bind(
            selfToken = { conn?.token },
            // A device of the acta on this network gets its signals by UDP; the rest, through the proxy.
            signalSend = { to, msg -> if (lan?.sendSignal(to, msg) != true) runCatching { conn?.sendTo(listOf(to), msg) } },
            deliver = { from, text ->
                traffic.peer(true, d.route(from) ?: "webrtc", from, conn?.pubkeyOfToken(from), utf8Length(text))
                val c = conn ?: return@bind
                val payload = runCatching { kotlinx.serialization.json.Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return@bind
                // The account's CDN: its messages are the transport's, and the rest counts as received.
                if (c.cdnFromDirect(from, text, null, payload)) return@bind
                scope.launch { deliver(c, ProxyConnection.Incoming(from, null, payload, via = ProxyConnection.directVia(d.route(from)))) }
            },
            deliverBinary = { from, bytes ->
                traffic.peer(true, d.route(from) ?: "webrtc", from, conn?.pubkeyOfToken(from), bytes.size)
                val c = conn ?: return@bind
                val inc = try { ProxyConnection.incomingPackage(from, null, bytes, via = ProxyConnection.directVia(d.route(from))) }
                    catch (e: BinPack.BadPack) { onWarn("dropped a binary message that does not unpack (${e.code})", e); null } ?: return@bind
                if (c.cdnFromDirect(from, null, bytes, inc.payload)) return@bind
                scope.launch { deliver(c, inc) }
            },
        )
    }

    /**
     * THE WEBRTC SIGNALS GO OVER THE LOCAL NETWORK between devices of this profile's acta
     * (proxy-client 0.59.0, `docs/senales-locales.md`): two of them on the same network negotiate
     * their direct channel without the proxy. Anyone else, or a device elsewhere, still signals
     * through the proxy. Android needs a `WifiManager.MulticastLock` ([acquireMulticast]) and
     * `CHANGE_WIFI_MULTICAST_STATE`. False, with a warning, when there is no acta with another
     * device or this network has no UDP: then nothing changes.
     */
    fun useLanSignals(acquireMulticast: (() -> (() -> Unit))? = null): Boolean {
        if (profile.lanMembers.none { it.pub != profile.publickey }) return false
        val l = LanSignals(
            myPub = profile.publickey, keys = profile.deviceKeys, members = { profile.lanMembers }, myToken = { conn?.token }, app = app,
            onSignal = { _, fromToken, body -> if (fromToken != null) direct?.handleSignal(fromToken, body) },
            // A device of the account on this network: ask it now what it keeps for me (the CDN).
            onPeer = { pub, _, _ -> conn?.cdnAskFound(pub) },
            acquireMulticast = acquireMulticast,
        )
        try { l.start() } catch (e: Exception) { onWarn("no local signals on this network", e); return false }
        lan?.stop()
        lan = l
        return true
    }

    fun onMessage(l: (Message) -> Unit): () -> Unit { messageListeners.add(l); return { messageListeners.remove(l) } }

    private val arrivingListeners = CopyOnWriteArrayList<(Arriving) -> Unit>()
    /** Each part of a big message as it comes ([Arriving]): for «receiving…» in a chat. */
    fun onIncoming(l: (Arriving) -> Unit): () -> Unit { arrivingListeners.add(l); return { arrivingListeners.remove(l) } }
    /** Who sent the parts still open, and by which road the last one came (to say so if they expire). */
    private val arrivingFrom = java.util.concurrent.ConcurrentHashMap<String, Triple<String?, String?, String>>()
    private fun arriving(a: Arriving) = arrivingListeners.forEach { runCatching { it(a) } }

    init {
        // One that stopped halfway is SAID: the whole message is lost with it.
        parts.onExpire = { sender, id, n, missing ->
            arrivingFrom.remove("$sender|$id")?.let { (token, pub, via) -> arriving(Arriving(token, pub, sender, id, n - missing, n, failed = true, via = via, code = "parts-incomplete")) }
            onWarn("a message in parts stopped halfway ($missing of $n missing)", null)
        }
        // PARTS STOPPED COMING (owner, 2026-12-18): the missing ones are asked for to whoever sealed
        // them, by their connection if known, else by their key (the queue gives it to them later).
        parts.onAsk = { sender, id, miss, n, got, asks ->
            val from = arrivingFrom["$sender|$id"]
            if (from != null) arriving(Arriving(from.first, from.second, sender, id, got, n, via = from.third, asking = asks))
            scope.launch {
                val (token, pub, _) = from ?: Triple(null, null, "")
                val ask = MessageParts.ask(id, miss)
                try {
                    when {
                        token != null -> sendSealedTo(token, ask, listOf(sender), pub)
                        pub != null -> sendSealed(pub, ask, listOf(sender), quiet = true)
                        else -> onWarn("parts stopped coming and there is nobody to ask", null)
                    }
                } catch (e: Exception) { onWarn("could not ask for the missing parts", e) }
            }
        }
        scope.launch { while (true) { delay(5_000); parts.tick() } }
    }

    /**
     * Somebody asks for parts of something I sent: resent as they went (sealed), only to a holder
     * of one of the keys they were sealed to; what is not kept any more is said.
     */
    private fun onPartsAsk(c: ProxyConnection, inc: ProxyConnection.Incoming, payload: JsonObject, sender: String) {
        val (id, miss) = MessageParts.readAsk(payload) ?: run { onWarn("a bad ask for parts", null); return }
        val sent = sentParts.get(id)
        if (sent == null || sender !in sent.keys) { onWarn("asked for parts I do not have (gone, or not theirs)", null); return }
        val pk = inc.fromPubkey ?: inc.from?.let { c.pubkeyOfToken(it) }
        scope.launch {
            for (i in miss) {
                val part = sent.parts.getOrNull(i) ?: continue
                val token = inc.from
                when {
                    // They asked for it: it is awake, or it will be. No ring.
                    token != null && pk != null -> c.sendToOrElse(token, part) { c.sendByPubkey(pk, part, quiet = true, toApp = app) }
                    token != null -> c.sendTo(listOf(token), part)
                    pk != null -> c.sendByPubkey(pk, part, quiet = true, toApp = app)
                }
                delay(20)
            }
        }
    }

    /** A part: rejoined, and said how far it got. The whole message once the last one is in; null until then. */
    private fun part(c: ProxyConnection, inc: ProxyConnection.Incoming, sender: String, head: JsonElement?, add: () -> JsonElement?): JsonElement? {
        val (id, n) = MessageParts.headOf(head) ?: return add()
        val claimed = inc.fromPubkey ?: inc.from?.let { c.pubkeyOfToken(it) }
        val key = "$sender|$id"
        // Each part from the queue is acknowledged once the message is whole (or failed): if the app
        // dies halfway, the proxy hands over again the ones that had arrived.
        inc.ack?.let { it.hold(); partAcks.getOrPut(key) { java.util.Collections.synchronizedList(mutableListOf()) }.add(it) }
        fun releaseParts() { partAcks.remove(key)?.let { l -> synchronized(l) { l.toList() }.forEach { it.release() } } }
        val whole = try { add() } catch (e: MessageParts.PartError) {
            releaseParts()
            if (arrivingFrom.remove(key) != null) arriving(Arriving(inc.from, claimed, sender, id, 0, n, failed = true, via = inc.via, code = e.code))
            throw e
        }
        if (whole != null) {
            releaseParts()
            arrivingFrom.remove(key)
            arriving(Arriving(inc.from, claimed, sender, id, n, n, done = true, via = inc.via))
            return whole
        }
        arrivingFrom[key] = Triple(inc.from, claimed, inc.via)
        parts.progress(sender, id)?.let { (got, of) -> arriving(Arriving(inc.from, claimed, sender, id, got, of, via = inc.via)) }
        return null
    }
    fun onStatus(l: (Status) -> Unit): () -> Unit { statusListeners.add(l); return { statusListeners.remove(l) } }
    fun onEvent(l: (ProxyConnection.Event) -> Unit): () -> Unit { eventListeners.add(l); return { eventListeners.remove(l) } }
    /** Every time the session is (again) online and identified: re-greet, flush an outbox… */
    fun onOnline(l: () -> Unit): () -> Unit { onlineListeners.add(l); return { onlineListeners.remove(l) } }

    @Volatile var status: Status = Status("connecting", urls.first()); private set
    val url: String get() = urls[urlIndex % urls.size]
    val isOnline: Boolean get() = status.state == "online"
    val token: String? get() = conn?.token

    private fun setStatus(s: Status) { status = s; statusListeners.forEach { runCatching { it(s) } } }

    init { require(urls.isNotEmpty()) { "at least one proxy url" } }

    /** Starts the loop. Returns at once; [awaitOnline] waits for the first connection. */
    fun start() {
        if (loop != null) return
        DotrinoNetwork.register(statsSource)
        loop = scope.launch {
            var fails = 0
            while (isActive && !closed) {
                val u = url
                setStatus(Status("connecting", u))
                val c = ProxyConnection(u, app, traffic, cdnStore)   // this app, for rings and the queue
                try {
                    c.connect()
                    // The queue's acknowledgement waits for the envelope to be opened and handed over.
                    var upAt = Long.MAX_VALUE
                    c.onMessage { inc ->
                        inc.ack?.hold(); openingNow.incrementAndGet()
                        if (!isSignal(inc.payload)) came.add(inc.queued, inc.queuedAt, upAt)
                        scope.launch { try { deliver(c, inc) } finally { inc.ack?.release(); openingNow.decrementAndGet() } }
                    }
                    c.onEvent { e ->
                        // A peer that left takes its direct channel with it (tokens are not reused).
                        if (e is ProxyConnection.Event.PeerGone) runCatching { direct?.close(e.token) }
                        eventListeners.forEach { runCatching { it(e) } }
                    }
                    c.accountMembers = accountMembers
                    // The CDN goes by the ladder: over the direct road this session keeps, when open.
                    c.cdnDirect = object : ProxyConnection.CdnDirect {
                        override fun isOpen(token: String) = direct?.isOpen(token) == true
                        override fun send(token: String, msg: JsonObject) = direct?.sendBinary(token, BinPack.pack(msg)) == true
                    }
                    c.identifyAs(profile.publickey) { profile.signData(it) }
                    conn = c
                    // Without my key announced nobody can seal to me. It is signed by the
                    // profile; a phone whose acta does not let it sign cannot announce, and
                    // that is said instead of pretending.
                    try { c.announceEncPub(profile.publickey, profile.encPub) { profile.signData(it) } }
                    catch (e: Exception) { onWarn("could not announce my encryption key", e) }
                    direct?.let { d -> turn?.start(d) }
                    scope.launch { registerPush(c) }
                    fails = 0; looking = false
                    upAt = System.currentTimeMillis()
                    openedAt[u] = upAt; onlineAt = upAt
                    connections++
                    setStatus(Status("online", u))
                    onlineListeners.forEach { runCatching { it() } }
                    val why = c.awaitClosed()
                    conn = null
                    if (closed) break
                    setStatus(Status("offline", u, why))
                } catch (e: Exception) {
                    conn = null
                    runCatching { c.close() }
                    if (closed) break
                    fails++
                    setStatus(Status("offline", u, e.message))
                    onWarn("connection to $u failed", e)
                    if ((looking || fails >= FAILS_BEFORE_FAILOVER) && urls.size > 1) { urlIndex++; fails = 0; looking = false }
                }
                delay(minOf(MAX_BACKOFF_MS, 1000L shl minOf(fails, 5)))
            }
            setStatus(Status("closed", url))
        }
    }

    /**
     * Drops this connection and opens another. For when it looks alive and is not: Android froze the
     * app and the socket died meanwhile, and what the proxy delivered there nobody saw. The new one
     * empties the queue and asks the account's devices for what never arrived ([accountMembers]).
     * [other]: to the next of [urls]. Each federated proxy has its own queue, and what waits in one is
     * not handed over by another.
     */
    fun reconnect(other: Boolean = false) {
        if (other && urls.size > 1) { urlIndex++; looking = true }
        conn?.close()
    }

    /** Waits until online (or [timeoutMs] passes). */
    suspend fun awaitOnline(timeoutMs: Long = 15_000): Boolean {
        if (isOnline) return true
        val d = CompletableDeferred<Unit>()
        val off = onOnline { d.complete(Unit) }
        try { return withTimeoutOrNull(timeoutMs) { d.await(); true } ?: isOnline } finally { off() }
    }

    fun close() {
        closed = true
        lan?.stop()
        turn?.stop()
        DotrinoNetwork.unregister(statsSource)
        runCatching { direct?.closeAll() }
        runCatching { conn?.close() }
        loop?.cancel()
        scope.cancel()
    }

    private fun live(): ProxyConnection = conn ?: throw SessionError("not connected to the proxy", "disconnected")

    /**
     * WHAT EACH MESSAGE'S RING SAYS ([RingMark.of] for the messenger's): sealed to whoever gets it, so
     * their phone knows which chat it is before the network. Null = this app does not mark its rings.
     */
    @Volatile var ringMark: ((JsonObject) -> RingMark?)? = null

    /**
     * To the queue of [pubkey], with its mark. What is not for announcing does not ring at all, whatever
     * road brought it here: an ack that went by token and found it dead used to ring their phone.
     */
    private suspend fun toQueue(c: ProxyConnection, pubkey: String, body: ByteArray, payload: JsonObject, keys: List<String>, quiet: Boolean = false) {
        val mark = ringMark?.invoke(payload)
        val silent = quiet || mark?.kind == RingMark.Kind.NONE
        val ring = if (silent || mark == null || keys.isEmpty()) null else try { RingMark.seal(mark, profile, keys.first()) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { onWarn("could not seal the mark of a ring: it goes without one", e); null }
        c.sendByPubkey(pubkey, body, silent, toApp = app, ring = ring)
    }

    /** [toQueue] from the proxy's «that token is gone», which does not wait. */
    private fun toQueueSoon(c: ProxyConnection, pubkey: String, body: ByteArray, payload: JsonObject, keys: List<String>) {
        scope.launch {
            try { toQueue(c, pubkey, body, payload, keys) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { onWarn("a message for a connection that is gone could not be queued", e) }
        }
    }

    private fun isSignal(payload: JsonObject) = (payload["t"] as? JsonPrimitive)?.content.let { it == DirectTransport.RTC_TAG || it == BleWire.TAG }

    /**
     * THE KEYS LIVE IN ANOTHER APP, and on a phone just woken it may not answer in time (dueño,
     * 2026-12-24: notices eaten). That was taken for «this is not for me»: the message was dropped
     * without a word, acknowledged, and the proxy deleted it. Now it is asked again, and if it still
     * does not answer, the message stays in the proxy and is counted ([unopened]).
     * Null: it is not for me, was tampered with, or could not be opened now.
     */
    private suspend fun <T : Any> opened(inc: ProxyConnection.Incoming, open: suspend () -> T): T? {
        for (wait in longArrayOf(500, 1_500, -1)) {
            try { return open() }
            catch (e: kotlinx.coroutines.CancellationException) { inc.ack?.keep(); throw e }
            catch (e: Exception) {
                val code = (e as? IdentityClient.IdentityError)?.code ?: if (e is android.os.RemoteException) IdentityClient.GONE else return null
                if (wait >= 0) { delay(wait); continue }
                notOpened.incrementAndGet(); inc.ack?.keep()
                onWarn("a message could not be opened, the keys did not answer ($code)" + (if (inc.ack != null) ": it stays in the proxy" else ""), null)
            }
        }
        return null
    }

    private suspend fun deliver(c: ProxyConnection, inc: ProxyConnection.Incoming) {
        // The signalling of the direct road is a control frame of the transport (like the
        // greeting): it carries no user content and goes to the WebRTC layer, not the app.
        if (isSignal(inc.payload)) {
            val d = direct
            if (d != null && inc.from != null) d.handleSignal(inc.from, inc.payload)
            return
        }
        val bin = inc.packed?.takeIf { BinPack.isBinSealed(it) }
        if (bin == null && !sealing.isSealed(inc.payload)) {
            onWarn("dropped a message that arrived unsealed", null)
            return
        }
        val payload: JsonElement
        val senderEncPub: String
        if (bin != null) {
            // Sealed to somebody else, or tampered with. Staying quiet is the point.
            val (inner, sender) = opened(inc) { sealing.openBinaryPacked(bin) } ?: return
            payload = if (MessageParts.isPart(inner.json)) {
                // A part of a big message (`parts.js`): grouped by the key that sealed it.
                try { part(c, inc, sender, inner.json) { parts.add(sender, inner) } ?: return } catch (e: MessageParts.PartError) { onWarn("dropped a bad part of a message", e); return }
            } else inner.resolved()
            senderEncPub = sender
        } else {
            val opened = opened(inc) { sealing.open(inc.payload) } ?: return
            payload = if (MessageParts.isPart(opened.payload)) {
                try { part(c, inc, opened.senderEncPub, opened.payload) { parts.add(opened.senderEncPub, opened.payload) } ?: return } catch (e: MessageParts.PartError) { onWarn("dropped a bad part of a message", e); return }
            } else opened.payload
            senderEncPub = opened.senderEncPub
        }
        if (payload !is JsonObject) { onWarn("dropped a sealed payload that is not an object", null); return }
        if (Mailbox.isNack(payload)) { scope.launch { onMailboxNack(c, inc, payload) }; return }
        if (MessageParts.isAsk(payload)) { onPartsAsk(c, inc, payload, senderEncPub); return }
        if (Mailbox.isNotice(payload)) {
            // The notice from the queue is acknowledged when the file came down whole; a passing
            // failure (no network) keeps it in the proxy for the next connection.
            val ack = inc.ack
            ack?.hold()
            scope.launch {
                val done = try { fetchMailbox(c, inc, payload, senderEncPub) } catch (e: Exception) { false }
                if (!done) ack?.keep()
                ack?.release()
            }
            return
        }
        emit(c, inc, payload, senderEncPub, viaMailbox = false)
    }

    private fun emit(c: ProxyConnection, inc: ProxyConnection.Incoming, payload: JsonObject, senderEncPub: String, viaMailbox: Boolean) {
        val claimed = inc.fromPubkey ?: inc.from?.let { c.pubkeyOfToken(it) }
        val m = Message(inc.from, claimed, payload, senderEncPub, inc.queued, inc.queuedAt, viaMailbox = viaMailbox, ack = inc.ack)
        messageListeners.forEach { runCatching { it(m) } }
    }

    /**
     * Downloads what a notice points to, checks and decrypts it with the notice's key, and delivers
     * it. The notice came sealed: it says who sent it and carries the hash and the key. What comes
     * out is the message itself (not another notice: that is not followed).
     */
    /** True when it is over (handed over, already here, or a notice that will never come down); false on a passing failure. */
    private suspend fun fetchMailbox(c: ProxyConnection, inc: ProxyConnection.Incoming, notice: JsonObject, sender: String): Boolean {
        // WHAT IS ALREADY HERE IS NOT DOWNLOADED AGAIN ([hasMessage]). A notice with no id (from before
        // proxy-client 0.71.0) is downloaded as always.
        val mid = Mailbox.messageId(notice) ?: return downloadMailbox(c, inc, notice, sender)
        val key = "$sender|$mid"
        // Already coming down (another copy of the same notice): this one is acknowledged, the other brings the file.
        if (!fetching.add(key)) return true
        try {
            val claimed = inc.fromPubkey ?: inc.from?.let { c.pubkeyOfToken(it) }
            val had = try { hasMessage?.invoke(Arriving(inc.from, claimed, sender, mid, 0, 1)) ?: false } catch (e: Exception) {
                onWarn("could not tell whether a message is already here", e); return false
            }
            return had || downloadMailbox(c, inc, notice, sender)
        } finally { fetching.remove(key) }
    }

    private suspend fun downloadMailbox(c: ProxyConnection, inc: ProxyConnection.Incoming, notice: JsonObject, sender: String): Boolean {
        // WHAT COMES DOWN IS COUNTED TOO ([Arriving]), like the parts: without this a file through the
        // mailbox showed no «receiving…» until it was whole. In blocks of 64 KiB; the id from the hash.
        val claimed = inc.fromPubkey ?: inc.from?.let { c.pubkeyOfToken(it) }
        val firstPart = (notice["parts"] as? kotlinx.serialization.json.JsonArray)?.firstOrNull() as? JsonObject
        val id = "mb-" + ((notice["sha256"] as? JsonPrimitive)?.content ?: (firstPart?.get("sha256") as? JsonPrimitive)?.content ?: "").take(16)
        fun blocks(n: Long) = ((n + Mailbox.PROGRESS_BLOCK - 1) / Mailbox.PROGRESS_BLOCK).toInt()
        val of = blocks((notice["size"] as? JsonPrimitive)?.longOrNull ?: 0L).coerceAtLeast(1)
        var last = -1
        val via = if ((notice["via"] as? JsonPrimitive)?.content == "tunnel") "tunnel" else "mailbox"
        fun progress(got: Long) {
            val b = blocks(got).coerceAtMost(of)
            if (b == last || b == of) return
            last = b
            arriving(Arriving(inc.from, claimed, sender, id, b, of, via = via))
        }
        progress(0)
        val (kind, plain) = try { Mailbox.fetch(notice, http, ::progress) } catch (e: Exception) {
            // A download that stopped sending (OkHttp's read timeout) is a stall, as in the JS pillar.
            val code = ProfileTransport.codeOf(e) ?: (if (e is java.net.SocketTimeoutException || e.cause is java.net.SocketTimeoutException) "mailbox-stalled" else "mailbox-failed")
            onWarn("could not fetch a message from the sender's mailbox ($code)", e)
            // THE SENDER IS TOLD (owner, 2026-12-15) and resends it by the next step. Once told, this
            // notice is over even if the failure was passing; if it could not be told, as before.
            // [Arriving.retrying] tells the chat which: «resending it another way» or «did not arrive».
            val told = nackMailbox(c, inc, notice, sender, e)
            arriving(Arriving(inc.from, claimed, sender, id, last.coerceAtLeast(0), of, failed = true, via = via, code = code, status = (e as? Mailbox.MailboxError)?.status, retrying = told))
            if (told) return true
            return !Mailbox.transient(e)
        }
        arriving(Arriving(inc.from, claimed, sender, id, of, of, done = true, via = via))
        val payload = try {
            if (kind == "bin") BinPack.unpack(plain).resolved() as? JsonObject
            else kotlinx.serialization.json.Json.parseToJsonElement(String(plain, Charsets.UTF_8)) as? JsonObject
        } catch (e: Exception) { null }
        if (payload == null || Mailbox.isNotice(payload)) { onWarn("dropped a mailbox message that does not unpack (mailbox-bad-content)", null); return true }
        emit(c, inc, payload, sender, viaMailbox = true)
        return true
    }

    /** Tells the sender of [notice] that it did not come down. True if it went out. */
    private suspend fun nackMailbox(c: ProxyConnection, inc: ProxyConnection.Incoming, notice: JsonObject, sender: String, e: Throwable): Boolean {
        val mid = Mailbox.messageId(notice) ?: return false
        val rid = (notice["rid"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return false
        val claimed = inc.fromPubkey ?: inc.from?.let { c.pubkeyOfToken(it) } ?: return false
        return try {
            val nack = buildJsonObject {
                put("t", Mailbox.NACK_TAG); put("id", mid); put("rid", rid)
                (notice["via"] as? JsonPrimitive)?.takeIf { it.isString }?.let { put("via", it.content) }
                put("code", ProfileTransport.codeOf(e) ?: "mailbox-failed")
                (e as? Mailbox.MailboxError)?.status?.let { put("status", it) }
            }
            val sealed = sealing.sealBinary(nack, listOf(sender))
            val from = inc.from
            if (from != null) c.sendToOrElse(from, sealed) { c.sendByPubkey(claimed, sealed, quiet = true) } else c.sendByPubkey(claimed, sealed, quiet = true)
            true
        } catch (x: Exception) { false }
    }

    /**
     * The receiver could not download what went through my mailbox: it goes again by the next step,
     * the proxy in parts, if it fits. If it is no longer kept, or does not fit, `send_failed`.
     */
    private suspend fun onMailboxNack(c: ProxyConnection, inc: ProxyConnection.Incoming, nack: JsonObject) {
        if ((nack["rid"] as? JsonPrimitive)?.content != instanceId) return   // another instance with the same key
        val id = (nack["id"] as JsonPrimitive).content
        val code = (nack["code"] as? JsonPrimitive)?.content ?: "mailbox-failed"
        val step = (nack["via"] as? JsonPrimitive)?.content ?: "mailbox"
        val from = inc.fromPubkey ?: inc.from?.let { c.pubkeyOfToken(it) }
        val big = bigSent[id]
        if (big == null || (from != null && from != big.pubkey)) {
            problem(SendProblem("send_failed", id, from, step, "mailbox-nack-gone"))
            return
        }
        bigSent.remove(id)
        problem(SendProblem("transport_step_failed", id, big.pubkey, step, code, remote = true))
        try { sendProxyParts(c, inc.from ?: big.token, big.pubkey, big.payload, big.keys, big.size) }
        catch (e: Exception) { problem(SendProblem("send_failed", id, big.pubkey, "proxy", ProfileTransport.codeOf(e) ?: "send-failed")) }
    }

    /**
     * The last step: the proxy in parts. Live by [token] up to 25 MB (what is left goes to the queue
     * if a dead token and the whole fits there), or waiting in the queue by [pubkey] up to 8 MB.
     */
    private suspend fun sendProxyParts(c: ProxyConnection, token: String?, pubkey: String, payload: JsonObject, keys: List<String>, size: Int) {
        if (size > (if (token != null) Mailbox.RELAY_MAX_BYTES else Mailbox.QUEUE_MAX_BYTES)) throw Mailbox.needsDirectOrConfig(size, true)
        val fitsQueue = size <= Mailbox.QUEUE_MAX_BYTES
        for (part in sealedParts(sealing, payload, keys, Mailbox.PROXY_PART_BYTES, sentParts)) {
            when {
                token != null && fitsQueue -> c.sendToOrElse(token, part) { toQueueSoon(c, pubkey, part, payload, keys) }
                token != null -> c.sendTo(listOf(token), part)
                else -> toQueue(c, pubkey, part, payload, keys)
            }
            delay(20)
        }
    }

    /** Waits up to [ms] for a direct channel with [token] (opening one underneath). */
    private suspend fun waitDirect(token: String, ms: Long = Mailbox.DIRECT_WAIT_MS): Boolean {
        val d = direct ?: return false
        if (d.isOpen(token)) return true
        d.upgrade(token)
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (d.isOpen(token)) return true
            delay(100)
        }
        return d.isOpen(token)
    }

    /**
     * The message goes up ONCE to my mailbox, encrypted with a fresh key; [pubkey] gets the notice
     * (URL, key and hash) sealed to [keys] — every device of the person opens the same upload.
     */
    /**
     * The mailbox step, and if it fails the next one (the proxy in parts), saying so (`SendProblem`).
     * Without a mailbox configured (`no-mailbox`) it just goes on. The notice carries the message id
     * and this instance, for the «could not download it».
     */
    private suspend fun sendViaMailbox(pubkey: String, token: String?, payload: JsonObject, size: Int, keys: List<String>) {
        val c = live()
        val t = transport
        val id = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        var cause: Throwable? = null
        if (t != null) {
            val notice = try { Mailbox.post(t, payload.toString().toByteArray(Charsets.UTF_8), "json", http) } catch (e: Exception) { cause = e; null }
            if (notice != null) {
                val withId = buildJsonObject { notice.forEach { (k, v) -> put(k, v) }; put("id", id); put("via", "mailbox"); put("rid", instanceId) }
                toQueue(c, pubkey, sealing.sealBinary(withId, keys), payload, keys)
                val now = System.currentTimeMillis()
                bigSent.entries.removeIf { now - it.value.at > BIG_KEEP_MS }
                bigSent[id] = BigSent(pubkey, token, payload, keys, size, now)
                return
            }
            val code = ProfileTransport.codeOf(cause!!) ?: "mailbox-failed"
            if (code != "no-mailbox" && code != "no-transport-permission") problem(SendProblem("transport_step_failed", id, pubkey, "mailbox", code))
        }
        try { sendProxyParts(c, token, pubkey, payload, keys, size) } catch (e: Mailbox.MailboxError) {
            if (cause != null) e.initCause(cause)
            throw e
        }
        if (token != null) direct?.upgrade(token)
    }

    /** The encryption key of an identity, VERIFIED against its signature. Throws with `code`. */
    suspend fun encPubOf(publickey: String): String = live().encPubOf(publickey)

    /** Whose this token is, according to its transport greeting (does not authenticate). */
    fun pubkeyOfToken(token: String): String? = conn?.pubkeyOfToken(token)

    /**
     * Sealed, BY TOKEN (live, and the road that can go direct). [recipientEncPubs]: every key
     * of the person (theirs + their card). Empty = the one their identity announced, found
     * through the greeting of that token.
     */
    // Main-safe: sealing (ECDH per key) and the sending run on Dispatchers.Default, whoever calls.
    suspend fun sendSealedTo(token: String, payload: JsonObject, recipientEncPubs: List<String> = emptyList(), peerPubkey: String? = null): Unit = withContext(Dispatchers.Default) {
        val c = live()
        val pk = peerPubkey ?: c.pubkeyOfToken(token)
        val keys = recipientEncPubs.ifEmpty {
            listOf(c.encPubOf(pk ?: throw SessionError("nobody has said whose this token is — greet it first", "no-peer-identity")))
        }
        val sealed = sealing.sealBinary(payload, keys)
        val d = direct
        if (d != null && d.isOpen(token)) {
            // The direct channel takes up to 64 KiB per message (libwebrtc): what passes
            // DIRECT_PART_BYTES goes in sealed PARTS (`parts.js`), which every pillar joins.
            if (sealed.size <= DIRECT_PART_BYTES && d.sendBinary(token, sealed)) {
                traffic.peer(false, d.route(token) ?: "webrtc", token, pk, sealed.size)
                return@withContext
            }
            if (sealed.size > DIRECT_PART_BYTES && sendDirectParts(d, token, payload, keys, pk)) return@withContext
        }
        // MORE THAN ONE PART (owner, 2026-12-15): it waits for the direct channel (or the profile's
        // TURN), then the mailbox, then the proxy in parts (25 MB live), then fails saying so.
        if (sealed.size > Mailbox.PROXY_PART_BYTES) {
            if (d != null && waitDirect(token) && sendDirectParts(d, token, payload, keys, pk)) return@withContext
            if (transport != null && pk != null) {
                sendViaMailbox(pk, token, payload, sealed.size, keys)
                return@withContext
            }
            if (sealed.size > Mailbox.RELAY_MAX_BYTES) throw Mailbox.needsDirectOrConfig(sealed.size, true)
            // A dead token sends the rest to the queue only if the whole message fits there.
            val queueOf = if (sealed.size <= Mailbox.QUEUE_MAX_BYTES) pk else null
            for (part in sealedParts(sealing, payload, keys, Mailbox.PROXY_PART_BYTES, sentParts)) {
                if (queueOf != null) c.sendToOrElse(token, part) { toQueueSoon(c, queueOf, part, payload, keys) }
                else c.sendTo(listOf(token), part)
                delay(20)
            }
            d?.upgrade(token)
            return@withContext
        }
        // Knowing whose it is, a dead token (they restarted) sends the SAME envelope to the queue.
        if (pk != null) c.sendToOrElse(token, sealed) { toQueueSoon(c, pk, sealed, payload, keys) }
        else c.sendTo(listOf(token), sealed)
        // And try to go direct for the next one, without waiting for anybody.
        d?.upgrade(token)
    }

    /**
     * Sends [payload] over the open direct channel in sealed BINARY parts (`splitBinParts` of
     * `parts.js`: the package of the message cut in slices, each slice the bytes of a part).
     * False if the channel took none (the caller tries the next road); once one went, a channel
     * that drops is said (`direct-lost`): the rest cannot go by the proxy without breaking it.
     */
    private suspend fun sendDirectParts(d: DirectTransport, token: String, payload: JsonObject, keys: List<String>, pubkey: String?): Boolean {
        var total = 0
        directParts(sealing, payload, keys, sentParts).forEachIndexed { i, sealed ->
            if (!d.sendBinary(token, sealed)) {
                if (i == 0) return false
                throw SessionError("the direct channel dropped in the middle of a message in parts", "direct-lost")
            }
            total += sealed.size
        }
        traffic.peer(false, d.route(token) ?: "webrtc", token, pubkey, total)
        return true
    }

    /**
     * NETWORK STATS: how much came in and went out, per connection, and by which road — what
     * `stats()` of `@dotrino/proxy-client` gives. The topbar's network sheet reads it.
     */
    fun networkStats(): NetworkStats {
        val c = conn
        val d = direct
        val (proxy, peers) = traffic.snapshot(routeOf = { t -> d?.route(t) }, pubkeyOf = { t -> c?.pubkeyOfToken(t) })
        return NetworkStats(url, app, c?.node, c?.token, isOnline, traffic.since, proxy, peers)
    }

    /**
     * Sealed, BY PUBKEY (the proxy's 24 h offline queue). [quiet]: queue without ringing. More
     * than one part (768 KB) goes through the profile's mailbox; without one, in parts through the
     * proxy up to 8 MB; more than that fails with `needs-direct-or-config` (send it by token to go direct).
     */
    suspend fun sendSealed(pubkey: String, payload: JsonObject, recipientEncPubs: List<String> = emptyList(), quiet: Boolean = false): Unit = withContext(Dispatchers.Default) {
        val c = live()
        val keys = recipientEncPubs.ifEmpty { listOf(c.encPubOf(pubkey)) }
        val sealed = sealing.sealBinary(payload, keys)
        if (sealed.size > Mailbox.PROXY_PART_BYTES) {
            if (transport != null) { sendViaMailbox(pubkey, null, payload, sealed.size, keys); return@withContext }
            if (sealed.size > Mailbox.QUEUE_MAX_BYTES) throw Mailbox.needsDirectOrConfig(sealed.size, true)
            for (part in sealedParts(sealing, payload, keys, Mailbox.PROXY_PART_BYTES, sentParts)) {
                toQueue(c, pubkey, part, payload, keys, quiet)
                delay(20)
            }
            return@withContext
        }
        // To the SAME app on their side (messenger → messenger): their other apps share the key.
        toQueue(c, pubkey, sealed, payload, keys, quiet)
    }

    suspend fun requestPairingCode(ttlMs: Long? = null) = live().requestPairingCode(ttlMs)
    suspend fun redeemPairingCode(code: String) = live().redeemPairingCode(code)

    /** Where [pubkey] is connected (only its [app] connection, if given): its token, or null. `locate` of the JS client. */
    suspend fun locate(pubkey: String, app: String? = null, timeoutMs: Long = 6000): String? = live().locate(pubkey, app, timeoutMs)

    /**
     * WHOSE IS THIS TOKEN: greets it and waits for its answer. Redeeming a code gives the
     * address but not the identity. It does not authenticate, and does not need to: what is
     * sent afterwards goes sealed to the key THAT identity announced signed.
     */
    suspend fun whoIs(token: String, timeoutMs: Long = 10_000): String? {
        val c = live()
        c.pubkeyOfToken(token)?.let { return it }
        val d = CompletableDeferred<String>()
        val off = c.onEvent { e -> if (e is ProxyConnection.Event.PeerIdentity && e.token == token) d.complete(e.publickey) }
        try {
            c.helloTo(token)
            return withTimeoutOrNull(timeoutMs) { d.await() }
        } finally { off() }
    }
}

/**
 * [payload] in sealed BINARY parts for the direct channel (`splitBinParts` of `parts.js`): its
 * package cut in at least two slices of up to [SealedSession.DIRECT_PART_BYTES], each slice the
 * bytes of a part `{ __dotrino_part: {id, i, n}, d }`, every part sealed on its own.
 */
internal suspend fun directParts(sealing: IdentitySealing, payload: JsonObject, keys: List<String>, sent: SentParts? = null): List<ByteArray> =
    sealedParts(sealing, payload, keys, SealedSession.DIRECT_PART_BYTES, sent)

/** [payload] in sealed BINARY parts of up to [max] bytes: the same as [directParts], for any road. */
internal suspend fun sealedParts(sealing: IdentitySealing, payload: JsonObject, keys: List<String>, max: Int, sent: SentParts? = null): List<ByteArray> {
    val whole = BinPack.pack(payload)
    val n = maxOf(2, (whole.size + max - 1) / max)
    val size = (whole.size + n - 1) / n
    val id = Crypto.randomBytes(12).joinToString("") { "%02x".format(it) }
    return (0 until n).map { i ->
        val slice = whole.copyOfRange(minOf(whole.size, i * size), minOf(whole.size, (i + 1) * size))
        val head = JsonObject(mapOf(
            MessageParts.TAG to JsonObject(mapOf("id" to JsonPrimitive(id), "i" to JsonPrimitive(i), "n" to JsonPrimitive(n))),
            "d" to BinPack.ref(0, slice.size),
        ))
        sealing.sealBinaryPacked(BinPack.pack(head, listOf(slice)), keys)
    }.also { sent?.keep(id, it, keys) }
}
