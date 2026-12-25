package com.dotrino.sdk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a ring decides ([RingWait]), with the ways it ate notices (dueño, 2026-12-22 and 24). The clock runs 20 times faster. */
class RingWaitTest {
    private val t0 = System.currentTimeMillis()
    private fun now() = t0 + (System.currentTimeMillis() - t0) * 20

    private inner class Phone(var online: Boolean = false, override var connections: Int = 0, override val proxies: Int = 1) : RingWait.Link {
        val arrivals = Arrivals()
        val scope = CoroutineScope(Dispatchers.Default)
        /** «same» or «other», for each connection it was asked to open. */
        val reconnects = mutableListOf<String>()
        var onReconnect: () -> Unit = {}
        override val came = RingArrivals(::now)
        // Already online = up for a while, well before any ring.
        override var onlineAt = if (online) now() - 60_000 else 0L
        private val opens = mutableListOf<Long>()
        override fun opened(since: Long) = opens.count { it >= since }.coerceAtMost(proxies)
        override val settled get() = online && arrivals.busy == 0
        override val received get() = arrivals.announced
        override val failed get() = arrivals.failed
        override fun reconnect(other: Boolean) { reconnects += if (other) "other" else "same"; online = false; scope.launch { delay(50); connect(); onReconnect() } }
        fun connect() { onlineAt = now(); opens += onlineAt; connections++; online = true }
        /** A message comes in: from the queue, saying when the proxy got it, or live. */
        fun arrives(queuedAt: Long? = null, handle: suspend () -> Unit) { came.add(queuedAt != null, queuedAt, onlineAt); arrivals.track(scope, { true }, handle = handle) }
        val wait = RingWait(this, ::now, 5)
        suspend fun ring(at: Long = now()) = withTimeout(5_000) { wait.await(at) }
    }

    @Test fun aMessageSlowToReachItsChatIsStillAnnounced() = runBlocking {
        val p = Phone(); val identityAnswers = CompletableDeferred<Unit>(); val rang = now()
        p.scope.launch {
            delay(30); p.connect()
            p.arrives(rang) { identityAnswers.await(); p.arrivals.announce() }
            delay(400)   // 8 s of the phone's clock: well past what it used to wait
            identityAnswers.complete(Unit)
        }
        assertEquals(RingWait.Result.SHOWN, p.ring(rang))
    }

    @Test fun aDeadConnectionThatSaysOnlineIsReplacedAndTheMessageComes() = runBlocking {
        val p = Phone(online = true, connections = 1); val rang = now()
        p.onReconnect = { p.arrives(rang) { p.arrivals.announce() } }
        assertEquals(RingWait.Result.SHOWN, p.ring(rang))
        assertEquals(listOf("same"), p.reconnects)
    }

    @Test fun whatIsNotKnownIsSaidAfterLookingInEveryProxy() = runBlocking {
        val p = Phone(online = true, connections = 1, proxies = 2)
        assertEquals(RingWait.Result.UNKNOWN, p.ring())
        assertEquals(listOf("same", "other"), p.reconnects)
    }

    @Test fun aRingForWhatAlreadyArrivedLiveIsNotSaidTwice() = runBlocking {
        val p = Phone(online = true, connections = 1)
        val rang = now()
        p.arrives { p.arrivals.announce() }
        while (p.arrivals.busy > 0) delay(1)
        assertEquals(RingWait.Result.NOTHING, p.ring(rang))
        assertTrue("the connection works: it is left alone", p.reconnects.isEmpty())
    }

    @Test fun aRingReachingThePhoneLateIsExplainedByWhatCameThen() = runBlocking {
        val p = Phone(online = true, connections = 1)
        val rang = now()
        p.arrives { p.arrivals.announce() }
        delay(1_000)   // 20 s of the phone's clock
        assertEquals(RingWait.Result.NOTHING, p.ring(rang))
    }

    @Test fun anEmptyQueueOnANewConnectionIsNotKnowing() = runBlocking {
        val p = Phone(); p.scope.launch { delay(30); p.connect() }
        assertEquals("it used to say there was nothing", RingWait.Result.UNKNOWN, p.ring())
        assertTrue(p.reconnects.isEmpty())
    }

    @Test fun anotherRingRightAfterDoesNotConnectAgain() = runBlocking {
        val p = Phone(proxies = 2); val rang = now(); p.scope.launch { delay(30); p.connect() }
        assertEquals(RingWait.Result.UNKNOWN, p.ring(rang))
        assertEquals(RingWait.Result.UNKNOWN, p.ring(rang + 100))
        assertEquals(listOf("other"), p.reconnects)
        // Tried again later, it does: the dead socket may have let the queue go meanwhile.
        withTimeout(5_000) { p.wait.await(rang, again = true) }
        assertEquals(listOf("other", "same", "other"), p.reconnects)
    }

    @Test fun aMessageThatCouldNotBeOpenedIsSaid() = runBlocking {
        val p = Phone(); val rang = now()
        p.scope.launch { delay(30); p.connect(); p.arrives(rang) { error("the identity app did not answer") } }
        assertEquals(RingWait.Result.UNKNOWN, p.ring(rang))
        assertTrue(p.arrivals.busy == 0)
    }

    @Test fun theLogSaysWhy() = runBlocking {
        val p = Phone(); p.scope.launch { delay(30); p.connect() }
        p.ring()
        assertTrue(p.wait.why(), Regex("connection=new reconnects=0 proxies=1/1 waited=\\d+ms came=queue:0,live:0 announced=0 failed=0 explained=false").matches(p.wait.why()))
    }

    @Test fun eachArrivalExplainsOneRing() {
        val c = RingArrivals { 1_000_000 }
        c.add(queued = true, queuedAt = 900_000, onlineAt = 950_000)
        assertFalse("rang before it was queued", c.explains(899_000))
        assertFalse("rang long after", c.explains(910_000))
        assertTrue(c.explains(900_030)); assertTrue("the twin of the other proxy", c.explains(900_300))
        assertFalse("another message", c.explains(901_500))
        c.add(queued = false, queuedAt = null, onlineAt = 999_500)
        assertFalse("live, on a connection newer than the ring", c.explains(999_000))
        assertTrue("live, on the one that was up", c.explains(999_800))
        c.add(queued = true, queuedAt = null, onlineAt = 0)
        assertFalse("kept by another device: it does not say when", c.explains(1_003_000))
    }

    @Test fun theProxyWritesQueuedAtAsADate() {
        fun of(v: String) = ProxyConnection.queuedAtOf(kotlinx.serialization.json.Json.parseToJsonElement("{$v}") as kotlinx.serialization.json.JsonObject)
        assertEquals(1_798_000_000_123L, of("\"queued_at\":\"${java.time.Instant.ofEpochMilli(1_798_000_000_123L)}\""))
        assertEquals(5L, of("\"queued_at\":5"))
        assertNull(of("")); assertNull(of("\"queued_at\":null"))
    }
}
