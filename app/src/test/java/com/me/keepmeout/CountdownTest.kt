package com.me.keepmeout

import com.me.keepmeout.schedule.Countdown
import com.me.keepmeout.schedule.ScheduleCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CountdownTest {

    @Test
    fun countdownNeedsItsWholeLengthToCountAsFull() {
        val deadline = 1_000_000L

        // The overlay rounds the remaining time up, so "30" is still on screen one second in.
        assertTrue(Countdown.isFull(deadline, deadline - 30_000L, 30))
        assertTrue(Countdown.isFull(deadline, deadline - 29_500L, 30))
        assertTrue(Countdown.isFull(deadline, deadline - 29_000L, 30))

        // Anything later would start at 29 seconds or less.
        assertFalse(Countdown.isFull(deadline, deadline - 28_999L, 30))
        assertFalse(Countdown.isFull(deadline, deadline - 5_000L, 30))
        assertFalse(Countdown.isFull(deadline, deadline, 30))
        assertFalse(Countdown.isFull(deadline, deadline + 5_000L, 30))
    }

    @Test
    fun zeroLengthCountdownIsAlwaysFull() {
        assertTrue(Countdown.isFull(1_000_000L, 1_000_000L, 0))
        assertTrue(Countdown.isFull(1_000_000L, 1_005_000L, 0))
    }

    @Test
    fun restartedWindowStartsOneWholeCountdownLaterAndKeepsTheEnd() {
        val now = 1_000_000L
        val window = Countdown.restartedWindow(now, 30, now + 3_600_000L)

        assertEquals(ScheduleCalculator.MANUAL_ID, window.scheduleId)
        assertEquals(now + 30_000L, window.startMillis)
        assertEquals(now + 3_600_000L, window.endMillis)
    }

    @Test
    fun restartedWindowLastsAtLeastAMinuteWhenTheOriginalEndIsGone() {
        val now = 1_000_000L

        assertEquals(now + 90_000L, Countdown.restartedWindow(now, 30, null).endMillis)
        assertEquals(now + 90_000L, Countdown.restartedWindow(now, 30, now + 10_000L).endMillis)
    }
}
