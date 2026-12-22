package com.dotrino.sdk

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a ring decides ([RingWait]), with the ways it ate notices (dueño, 2026-12-22). The clock runs 20 times faster. */
class RingWaitTest {
    private val t0 = System.currentTimeMillis()
    private fun now() = t0 + (System.currentTimeMillis() - t0) * 20

    private inner class Phone(var online: Boolean = false, connections: Int = 0) : RingWait.Link {
        val arrivals = Arrivals(::now)
        val scope = CoroutineScope(Dispatchers.Default)
        var quiet = true
        var reconnects = 0
        var onReconnect: () -> Unit = {}
        override val settled get() = online && quiet && arrivals.busy == 0
        override val received get() = arrivals.announced
        override val failed get() = arrivals.failed
        override val lastArrivalAt get() = arrivals.lastAt
        override val connections get() = connectionCount
        var connectionCount = connections
        override fun reconnect() { reconnects++; online = false; scope.launch { delay(50); onReconnect(); connectionCount++; online = true } }
        fun connect() { connectionCount++; online = true }
        suspend fun ring(at: Long = now()) = withTimeout(5_000) { RingWait(this@Phone, ::now, 5).await(at) }
    }

    @Test fun aMessageSlowToReachItsChatIsStillAnnounced() = runBlocking {
        val p = Phone(); val identityAnswers = CompletableDeferred<Unit>()
        p.scope.launch {
            delay(30); p.connect()
            p.arrivals.track(p.scope, { true }) { identityAnswers.await(); p.arrivals.announce() }
            delay(400)   // 8 s of the phone's clock: well past what it used to wait
            identityAnswers.complete(Unit)
        }
        assertEquals(RingWait.Result.SHOWN, p.ring())
    }

    @Test fun aDeadConnectionThatSaysOnlineIsReplacedAndTheMessageComes() = runBlocking {
        val p = Phone(online = true, connections = 1)
        p.onReconnect = { p.arrivals.track(p.scope, { true }) { p.arrivals.announce() } }
        assertEquals(RingWait.Result.SHOWN, p.ring())
        assertEquals(1, p.reconnects)
    }

    @Test fun aDeadConnectionWithNothingRecoveredSaysSomethingMayBeWaiting() = runBlocking {
        val p = Phone(online = true, connections = 1)
        assertEquals(RingWait.Result.UNKNOWN, p.ring())
        assertEquals("only once", 1, p.reconnects)
    }

    @Test fun aRingForWhatAlreadyArrivedLiveIsNotSaidTwice() = runBlocking {
        val p = Phone(online = true, connections = 1)
        val rang = now()
        p.arrivals.track(p.scope, { true }) { p.arrivals.announce() }
        while (p.arrivals.busy > 0) delay(1)
        assertEquals(RingWait.Result.NOTHING, p.ring(rang))
        assertEquals("the connection works: it is left alone", 0, p.reconnects)
    }

    @Test fun aRingReachingThePhoneLateIsExplainedByWhatCameThen() = runBlocking {
        val p = Phone(online = true, connections = 1)
        val rang = now()
        p.arrivals.track(p.scope, { true }) { p.arrivals.announce() }
        delay(1_000)   // 20 s of the phone's clock
        assertEquals(RingWait.Result.NOTHING, p.ring(rang))
    }

    @Test fun anEmptyQueueOnANewConnectionGivesNoNotice() = runBlocking {
        val p = Phone(); p.scope.launch { delay(30); p.connect() }
        assertEquals(RingWait.Result.NOTHING, p.ring())
        assertEquals(0, p.reconnects)
    }

    @Test fun aMessageThatCouldNotBeOpenedIsSaid() = runBlocking {
        val p = Phone()
        p.scope.launch { delay(30); p.connect(); p.arrivals.track(p.scope, { true }) { error("the identity app did not answer") } }
        assertEquals(RingWait.Result.UNKNOWN, p.ring())
        assertTrue(p.arrivals.busy == 0)
    }
}
