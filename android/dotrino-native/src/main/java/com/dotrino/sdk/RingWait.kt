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
 *    delivered to that dead socket, nothing came and it took that for «there was nothing». Now it
 *    opens another connection, and if not even so it knows what the ring was for, it says so.
 */
class RingWait(private val link: Link, private val now: () -> Long = System::currentTimeMillis, private val stepMs: Long = 200) {
    interface Link {
        /** Online, nothing on its way or half opened, and what came is already in its chat. */
        val settled: Boolean
        /** Messages and requests announced since the engine started. */
        val received: Int
        /** Messages that arrived and could not be put in the chat. */
        val failed: Int
        val lastArrivalAt: Long
        /** How many connections there have been: it moves when a new one is up. */
        val connections: Int
        fun reconnect()
    }

    /** The link of an app that speaks through a [SealedSession] and counts what arrives in [arrivals]. [quiet]: online and nothing more is coming, as the app sees it. */
    class SessionLink(private val session: SealedSession, private val arrivals: Arrivals, private val quiet: () -> Boolean) : Link {
        override val settled get() = session.isOnline && session.opening == 0 && arrivals.busy == 0 && quiet()
        override val received get() = arrivals.announced
        override val failed get() = arrivals.failed
        override val lastArrivalAt get() = arrivals.lastAt
        override val connections get() = session.connections
        override fun reconnect() = session.reconnect()
    }

    enum class Result {
        /** It arrived and announced itself. */
        SHOWN,
        /** Everything was read and none of it is for announcing. */
        NOTHING,
        /** Something may be waiting and it could not be read: the empty notice. */
        UNKNOWN,
    }

    companion object {
        /** Even when already online, it waits this long: the message can still be on its way. */
        const val MIN_WAIT_MS = 3_000L
        /** What arrived this long before the proxy rang explains the ring (delivered live, then rung). */
        const val EARLIER_MS = 10_000L
    }

    /** [rangAt]: when the proxy rang (it can reach the phone much later). The caller puts the timeout. */
    suspend fun await(rangAt: Long): Result {
        val start = now()
        val since = minOf(start, rangAt) - EARLIER_MS
        val received = link.received
        val failed = link.failed
        val connection = link.connections
        var reconnecting = false
        while (true) {
            if (link.settled && !(reconnecting && link.connections == connection)) {
                if (link.failed > failed) return Result.UNKNOWN
                if (link.received > received) return Result.SHOWN
                if (now() - start >= MIN_WAIT_MS) {
                    if (link.lastArrivalAt >= since) return Result.NOTHING
                    // This connection is new and emptied the queue: there was nothing.
                    if (link.connections != connection && !reconnecting) return Result.NOTHING
                    if (reconnecting) return Result.UNKNOWN
                    // It was already «online» when it rang and nothing came: that socket may be dead.
                    reconnecting = true
                    link.reconnect()
                }
            }
            delay(stepMs)
        }
    }
}

/**
 * What arrives in an app, from the session handing it over until the app has finished with it. The
 * app wraps its handler in [track] and says [announce] when it shows something to the person.
 */
class Arrivals(private val now: () -> Long = System::currentTimeMillis) {
    private val working = java.util.concurrent.atomic.AtomicInteger(0)
    private val shown = java.util.concurrent.atomic.AtomicInteger(0)
    private val broken = java.util.concurrent.atomic.AtomicInteger(0)
    /** When the last message of any kind arrived (0 = none yet). */
    @Volatile var lastAt: Long = 0; private set
    /** Arrived and not finished with yet. */
    val busy: Int get() = working.get()
    val announced: Int get() = shown.get()
    val failed: Int get() = broken.get()

    /** Counts it NOW, in the session's own call: [handle] runs later in [scope]. [onError] says whether it was something the person should have seen. */
    fun track(scope: kotlinx.coroutines.CoroutineScope, onError: (Throwable) -> Boolean, handle: suspend () -> Unit) {
        lastAt = now(); working.incrementAndGet()
        scope.launch { try { handle() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { if (onError(e)) broken.incrementAndGet() } }
            .invokeOnCompletion { working.decrementAndGet() }
    }

    fun announce() { shown.incrementAndGet() }
}
