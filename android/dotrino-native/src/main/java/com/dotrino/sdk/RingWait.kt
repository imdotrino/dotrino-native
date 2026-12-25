package com.dotrino.sdk

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * WHAT A RING WAS FOR, the same for every app (dueño, 2026-12-22: «debería ser una librería standard,
 * con eso resolvemos este problema en todo lado»). The proxy rings with no content; the phone wakes, fetches and decides whether
 * the message announced itself or a notice is still owed.
 *
 * It ate notices (dueño, 2026-12-22: «se las come»), two ways:
 *  - It only watched that nothing NEW arrived for a while, and gave up with the message already
 *    downloaded but not yet in its chat. Android froze the app there: no notice, no receipt, and the
 *    message showed up by surprise on opening the app. Now it waits for [Link.settled].
 *  - Frozen with a socket that died meanwhile, the session still said «online»: the proxy had
 *    delivered to that dead socket, nothing came and it took that for «there was nothing».
 *
 * And four more (dueño, 2026-12-24), all with a NEW connection that brought nothing. An empty queue on
 * a new connection does NOT mean there was nothing: the message can be held by the dead socket until
 * the proxy notices (up to a minute), in the queue of the other federated proxy, lost because it was
 * delivered live to that dead socket, or here and not opened because the identity app did not answer.
 * So [Result.NOTHING] needs to have SEEN what rang ([RingArrivals.explains]); anything else is UNKNOWN.
 */
class RingWait(private val link: Link, private val now: () -> Long = System::currentTimeMillis, private val stepMs: Long = 200) {
    interface Link {
        /** Online, nothing on its way or half opened, and what came is already in its chat. */
        val settled: Boolean
        /** Messages and requests announced since the engine started. */
        val received: Int
        /** Messages that arrived and could not be opened or put in the chat. */
        val failed: Int
        /** What the proxy has brought, to know what a ring was for. */
        val came: RingArrivals
        /** How many connections there have been: it moves when a new one is up. */
        val connections: Int
        /** When the current connection came up. */
        val onlineAt: Long
        /** The federated proxies this app uses: a message can wait in any of them. */
        val proxies: Int
        /** In how many of them a connection was opened from [since] on. */
        fun opened(since: Long): Int
        /** Another connection; with [other], to the next proxy. */
        fun reconnect(other: Boolean)
    }

    /** The link of an app that speaks through a [SealedSession] and counts what arrives in [arrivals]. [quiet]: online and nothing more is coming, as the app sees it. */
    class SessionLink(private val session: SealedSession, private val arrivals: Arrivals, private val quiet: () -> Boolean) : Link {
        override val settled get() = session.isOnline && session.opening == 0 && arrivals.busy == 0 && quiet()
        override val received get() = arrivals.announced
        override val failed get() = arrivals.failed + session.unopened
        override val came get() = session.came
        override val connections get() = session.connections
        override val onlineAt get() = session.onlineAt
        override val proxies get() = session.proxies
        override fun opened(since: Long) = session.openedSince(since)
        override fun reconnect(other: Boolean) = session.reconnect(other)
    }

    enum class Result {
        /** It arrived and announced itself. */
        SHOWN,
        /** What rang was seen, and it is not for announcing. */
        NOTHING,
        /** It is not known what rang: the app says nothing about it and tries again soon. */
        UNKNOWN,
    }

    companion object {
        /** Even when already online, it waits this long: the message can still be on its way. */
        const val MIN_WAIT_MS = 3_000L
        /** And this long on each connection it opens. */
        const val NEW_CONNECTION_MS = 1_000L
    }

    private var start = 0L
    private var fresh = 0L
    private var received = 0
    private var failed = 0
    private var reconnects = 0
    private var asked = -1
    private var explained = false

    /**
     * WHY it decided so, for the log: which connection, how long it waited, what came. No keys, names,
     * ids or text. Also good halfway, if the caller ran out of time.
     */
    fun why(): String {
        val connection = when {
            link.connections == 0 -> "none"
            link.connections == asked -> "reconnecting"
            link.onlineAt >= fresh -> "new"
            else -> "old"
        }
        return "connection=$connection reconnects=$reconnects proxies=${link.opened(fresh)}/${link.proxies} waited=${now() - start}ms " +
            "came=${link.came.summary(start)} announced=${link.received - received} failed=${link.failed - failed} explained=$explained"
    }

    /**
     * [rangAt]: when the proxy rang (it can reach the phone much later). [again]: an attempt after
     * another that did not know; the connections of that one do not count. The caller puts the timeout.
     */
    suspend fun await(rangAt: Long, again: Boolean = false): Result {
        start = now(); fresh = if (again) start else rangAt
        received = link.received; failed = link.failed
        while (true) {
            if (link.settled && link.connections != asked) {
                if (link.failed > failed) return Result.UNKNOWN
                explained = link.came.explains(rangAt)
                // With no time of its own (another device kept it, or the sender resent it live) it cannot be matched.
                if (link.received > received && (explained || link.came.untimed(start))) return Result.SHOWN
                if (now() - start >= MIN_WAIT_MS && now() - link.onlineAt >= NEW_CONNECTION_MS) {
                    if (explained) return Result.NOTHING
                    if (link.opened(fresh) >= link.proxies) return Result.UNKNOWN
                    // Up since before the ring: that socket may be dead. New and empty: the other proxy may have it.
                    asked = link.connections; reconnects++
                    link.reconnect(other = link.onlineAt >= fresh)
                }
            }
            delay(stepMs)
        }
    }
}

/**
 * WHAT CAME THROUGH THE PROXY and which ring each thing explains. The proxy says when it queued a
 * message (`queued_at`) and when it rang (`ts`), with the same clock and one right after the other: the
 * one of the ring is the one queued just before. Without this, a greeting that came at the same
 * time passed for the message that rang.
 */
class RingArrivals(private val now: () -> Long = System::currentTimeMillis) {
    private class One(val at: Long, val queuedAt: Long?, val live: Boolean, val onlineAt: Long) { var ring: Long? = null }
    private val all = ArrayDeque<One>()

    companion object {
        /** The proxy keeps the message and then rings: this is what keeping it may take, or crossing to the other proxy. */
        const val QUEUED_BEFORE_MS = 3_000L
        /** Two federated proxies ring for the same message, each with its clock. */
        const val SAME_RING_MS = 500L
        /** Live, only the phone's own clock says when it came. */
        const val LIVE_MS = 5_000L
        private const val MAX = 300
    }

    /** [queuedAt]: the proxy's time, if it came from the queue. [onlineAt]: when the connection that brought it came up. */
    @Synchronized fun add(queued: Boolean, queuedAt: Long?, onlineAt: Long) {
        all.addLast(One(now(), queuedAt, !queued, onlineAt))
        if (all.size > MAX) all.removeFirst()
    }

    /** How far [o] is from the ring of [rangAt], or null if it cannot be what rang. */
    private fun distance(o: One, rangAt: Long): Long? {
        if (o.ring?.let { kotlin.math.abs(it - rangAt) > SAME_RING_MS } == true) return null
        val d = when {
            o.queuedAt != null -> (rangAt - o.queuedAt).takeIf { it in -SAME_RING_MS..QUEUED_BEFORE_MS }
            o.live && o.onlineAt <= rangAt -> (rangAt - o.at).takeIf { it in -LIVE_MS..LIVE_MS }
            else -> null
        }
        return d?.let { kotlin.math.abs(it) }
    }

    /**
     * Did what rang at [rangAt] arrive? Each arrival explains ONE ring (and its twin of the other
     * proxy). Live, only on a connection that was up when it rang.
     */
    @Synchronized fun explains(rangAt: Long): Boolean {
        val best = all.filter { distance(it, rangAt) != null }.minByOrNull { distance(it, rangAt)!! } ?: return false
        if (best.ring == null) best.ring = rangAt
        return true
    }

    /** Something came from [since] on that does not say when the proxy got it. */
    @Synchronized fun untimed(since: Long) = all.any { it.at >= since && it.queuedAt == null }

    /** How many came from [since] on, for the log. */
    @Synchronized fun summary(since: Long): String {
        val l = all.filter { it.at >= since }
        return "queue:${l.count { !it.live }},live:${l.count { it.live }}"
    }
}

/**
 * What arrives in an app, from the session handing it over until the app has finished with it. The
 * app wraps its handler in [track] and says [announce] when it shows something to the person.
 */
class Arrivals {
    private val working = java.util.concurrent.atomic.AtomicInteger(0)
    private val shown = java.util.concurrent.atomic.AtomicInteger(0)
    private val broken = java.util.concurrent.atomic.AtomicInteger(0)
    /** Arrived and not finished with yet. */
    val busy: Int get() = working.get()
    val announced: Int get() = shown.get()
    val failed: Int get() = broken.get()

    /**
     * Counts it NOW, in the session's own call: [handle] runs later in [scope]. [onError] says whether it
     * was something the person should have seen. [ack] ([SealedSession.Message.ack]): the proxy keeps
     * the message until [handle] ends, and if it fails or is cut short, hands it over again.
     */
    fun track(scope: kotlinx.coroutines.CoroutineScope, onError: (Throwable) -> Boolean, ack: ProxyConnection.QueueAck? = null, handle: suspend () -> Unit) {
        ack?.hold(); working.incrementAndGet()
        scope.launch { try { handle() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { if (onError(e)) { broken.incrementAndGet(); ack?.keep() } } }
            .invokeOnCompletion { if (it != null) ack?.keep(); ack?.release(); working.decrementAndGet() }
    }

    fun announce() { shown.incrementAndGet() }
}
