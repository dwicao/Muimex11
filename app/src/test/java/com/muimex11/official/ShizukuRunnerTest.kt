package com.muimex11.official

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuRunnerTest {

    @Test
    fun awaitConditionReturnsImmediatelyWhenAlreadyTrue() {
        var sleeps = 0
        val ok = ShizukuRunner.awaitCondition(
            timeoutMs = 1_000,
            intervalMs = 150,
            nanoTime = { 0L },
            sleep = { sleeps++ }
        ) { true }
        assertTrue(ok)
        assertEquals(0, sleeps)
    }

    @Test
    fun awaitConditionPollsUntilConditionHolds() {
        var nowNs = 0L
        var sleeps = 0
        val ok = ShizukuRunner.awaitCondition(
            timeoutMs = 1_000,
            intervalMs = 150,
            nanoTime = { nowNs },
            sleep = { ms -> nowNs += ms * 1_000_000L; sleeps++ }
        ) { nowNs >= 450_000_000L }
        assertTrue("condition met at 450ms within 1000ms timeout", ok)
        assertTrue("polled more than once (sleeps=$sleeps)", sleeps >= 3)
        assertTrue("stopped near when condition held (now=${nowNs / 1_000_000}ms)", nowNs <= 600_000_000L)
    }

    @Test
    fun awaitConditionTimesOutWhenConditionNeverHolds() {
        var nowNs = 0L
        val ok = ShizukuRunner.awaitCondition(
            timeoutMs = 300,
            intervalMs = 150,
            nanoTime = { nowNs },
            sleep = { ms -> nowNs += ms * 1_000_000L }
        ) { false }
        assertFalse(ok)
        assertTrue("waited approximately the timeout (now=${nowNs / 1_000_000}ms)", nowNs in 300_000_000L..450_000_000L)
    }

    @Test
    fun awaitConditionZeroTimeoutStillChecksOnce() {
        var checks = 0
        val ok = ShizukuRunner.awaitCondition(
            timeoutMs = 0,
            nanoTime = { 0L },
            sleep = { }
        ) { checks++; false }
        assertFalse(ok)
        assertTrue("condition evaluated at least once", checks >= 1)
    }
}
