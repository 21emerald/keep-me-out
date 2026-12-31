package com.me.keepmeout

import com.me.keepmeout.usage.UsageDay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class UsageDayTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int = 0): Long =
        LocalDateTime.of(year, month, day, hour, minute, second)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()

    @Test
    fun statisticsDayStartsAtFourInTheMorning() {
        val afterMidnight = at(2026, 12, 31, 3, 59, 59)
        val reset = at(2026, 12, 31, 4, 0)
        val lateNight = at(2026, 12, 31, 23, 30)

        assertEquals(at(2026, 12, 30, 4, 0), UsageDay.bucketStart(afterMidnight, zone))
        assertEquals(reset, UsageDay.bucketStart(reset, zone))
        assertEquals(reset, UsageDay.bucketStart(lateNight, zone))
        assertEquals(at(2026, 12, 31, 4, 0), UsageDay.nextBucketStart(afterMidnight, zone))
        assertEquals(at(2027, 1, 1, 4, 0), UsageDay.nextBucketStart(lateNight, zone))
    }

    @Test
    fun runningSessionCountsUpAndCheckpointIsSeamless() {
        val t0 = at(2026, 12, 31, 10, 0)
        val state = UsageDay.start(UsageDay.State(UsageDay.bucketStart(t0, zone), 0L, 0L, 0L), t0, 100_000L)

        assertEquals(12_000L, UsageDay.usageMillis(state, t0 + 12_000L, 112_000L, zone))

        val checked = UsageDay.checkpoint(state, t0 + 12_000L, 112_000L, zone)
        assertEquals(12_000L, checked.accumulatedMillis)
        assertEquals(20_000L, UsageDay.usageMillis(checked, t0 + 20_000L, 120_000L, zone))

        val stopped = UsageDay.stop(checked, t0 + 20_000L, 120_000L, zone)
        assertFalse(stopped.active)
        assertEquals(20_000L, UsageDay.usageMillis(stopped, t0 + 9_000_000L, 9_000_000L, zone))
    }

    @Test
    fun sessionCrossingResetOnlyCountsTimeAfterFour() {
        val start = at(2026, 12, 31, 3, 59, 50)
        val reset = at(2026, 12, 31, 4, 0)
        val state = UsageDay.start(UsageDay.State(UsageDay.bucketStart(start, zone), 0L, 0L, 0L), start, 1_000L)

        // 20 seconds unlocked, 10 of them after the 4:00 reset.
        assertEquals(10_000L, UsageDay.usageMillis(state, start + 20_000L, 21_000L, zone))

        val checked = UsageDay.checkpoint(state, start + 20_000L, 21_000L, zone)
        assertEquals(reset, checked.bucketStart)
        assertEquals(10_000L, checked.accumulatedMillis)
        assertTrue(checked.active)

        val stopped = UsageDay.stop(checked, start + 30_000L, 31_000L, zone)
        assertEquals(20_000L, UsageDay.usageMillis(stopped, start + 40_000L, 41_000L, zone))
        // Next day starts from zero.
        assertEquals(0L, UsageDay.usageMillis(stopped, reset + 86_400_000L, 0L, zone))
    }

    @Test
    fun previousDayUsageIsNotShownAfterReset() {
        val day1 = at(2026, 12, 30, 20, 0)
        val day2 = at(2026, 12, 31, 5, 0)
        val state = UsageDay.stop(
            UsageDay.start(UsageDay.State(UsageDay.bucketStart(day1, zone), 0L, 0L, 0L), day1, 0L),
            day1 + 3_600_000L,
            3_600_000L,
            zone,
        )
        assertEquals(3_600_000L, UsageDay.usageMillis(state, day1 + 4_000_000L, 4_000_000L, zone))
        assertEquals(0L, UsageDay.usageMillis(state, day2, 0L, zone))

        // Starting again on the new day discards the old total.
        val next = UsageDay.start(state, day2, 0L, zone)
        assertEquals(0L, next.accumulatedMillis)
        assertEquals(5_000L, UsageDay.usageMillis(next, day2 + 5_000L, 5_000L, zone))
    }
}
