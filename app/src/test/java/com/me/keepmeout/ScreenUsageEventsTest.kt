package com.me.keepmeout

import com.me.keepmeout.usage.ScreenEvent
import com.me.keepmeout.usage.ScreenEventType
import com.me.keepmeout.usage.ScreenEventType.DEVICE_SHUTDOWN
import com.me.keepmeout.usage.ScreenEventType.KEYGUARD_HIDDEN
import com.me.keepmeout.usage.ScreenEventType.KEYGUARD_SHOWN
import com.me.keepmeout.usage.ScreenEventType.SCREEN_INTERACTIVE
import com.me.keepmeout.usage.ScreenEventType.SCREEN_NON_INTERACTIVE
import com.me.keepmeout.usage.ScreenUsageEvents
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class ScreenUsageEventsTest {
    private val zone = ZoneId.of("Asia/Shanghai")

    private fun at(day: Int, hour: Int, minute: Int, second: Int = 0): Long =
        LocalDateTime.of(2026, 12, day, hour, minute, second)
            .atZone(zone)
            .toInstant()
            .toEpochMilli()

    @Test
    fun countsOnlyTimeBetweenUnlockAndScreenOff() {
        val dayStart = at(31, 4, 0)
        val events = listOf(
            ScreenEvent(at(31, 4, 10), SCREEN_INTERACTIVE),
            // Screen on but still on the lock screen does not count.
            ScreenEvent(at(31, 4, 12), KEYGUARD_HIDDEN),
            ScreenEvent(at(31, 4, 22), SCREEN_NON_INTERACTIVE),
            ScreenEvent(at(31, 4, 30), SCREEN_INTERACTIVE),
            ScreenEvent(at(31, 4, 30), KEYGUARD_SHOWN),
            ScreenEvent(at(31, 4, 31), KEYGUARD_HIDDEN),
            ScreenEvent(at(31, 4, 41), KEYGUARD_SHOWN),
        )
        // 4:12-4:22 = 10 min, 4:31-4:41 = 10 min. 4:10-4:12 is screen on but locked.
        assertEquals(1_200_000L, ScreenUsageEvents.unlockedMillis(events, dayStart, at(31, 5, 0)))
    }

    @Test
    fun runningUnlockedSessionCountsUpToNow() {
        val dayStart = at(31, 4, 0)
        val events = listOf(
            ScreenEvent(at(31, 4, 12), KEYGUARD_HIDDEN),
            ScreenEvent(at(31, 4, 12), SCREEN_INTERACTIVE),
        )
        assertEquals(60_000L, ScreenUsageEvents.unlockedMillis(events, dayStart, at(31, 4, 13)))
        assertEquals(20_000L, ScreenUsageEvents.unlockedMillis(events, dayStart, at(31, 4, 12, 20)))
    }

    @Test
    fun sessionCrossingFourAmOnlyCountsAfterReset() {
        val dayStart = at(31, 4, 0)
        val events = listOf(
            ScreenEvent(at(31, 3, 50), SCREEN_INTERACTIVE),
            ScreenEvent(at(31, 3, 50), KEYGUARD_HIDDEN),
            ScreenEvent(at(31, 4, 0, 30), SCREEN_NON_INTERACTIVE),
        )
        // Unlocked at 3:50, locked at 4:00:30: only 30 seconds belong to the new day.
        assertEquals(30_000L, ScreenUsageEvents.unlockedMillis(events, dayStart, at(31, 5, 0)))
    }

    @Test
    fun deviceShutdownEndsTheSession() {
        val dayStart = at(31, 4, 0)
        val events = listOf(
            ScreenEvent(at(31, 4, 10), SCREEN_INTERACTIVE),
            ScreenEvent(at(31, 4, 10), KEYGUARD_HIDDEN),
            ScreenEvent(at(31, 4, 25), DEVICE_SHUTDOWN),
        )
        assertEquals(900_000L, ScreenUsageEvents.unlockedMillis(events, dayStart, at(31, 5, 0)))
    }
}
