package com.dotrino.sdk

import org.junit.Assert.assertEquals
import org.junit.Test

/** Una tanda, un trino: lo que llega dentro de BURST_MS desde el último trino no vuelve a sonar. */
class RingBurstTest {
    @Test fun aBurstRingsOnce() {
        val res = 900_001
        val rang = (0 until 10).count { RingBurst.takesTurn(res, now = 1_000L + it * 300L) }
        assertEquals(1, rang)
    }

    @Test fun afterTheGapItRingsAgain() {
        val res = 900_002
        assertEquals(true, RingBurst.takesTurn(res, now = 0L))
        assertEquals(false, RingBurst.takesTurn(res, now = RingBurst.BURST_MS - 1))
        assertEquals(true, RingBurst.takesTurn(res, now = RingBurst.BURST_MS))
    }

    @Test fun eachSoundHasItsOwnTurn() {
        assertEquals(true, RingBurst.takesTurn(900_003, now = 0L))
        assertEquals(true, RingBurst.takesTurn(900_004, now = 0L))
    }
}
