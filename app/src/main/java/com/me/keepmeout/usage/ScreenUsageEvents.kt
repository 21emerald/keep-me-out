package com.me.keepmeout.usage

enum class ScreenEventType {
    SCREEN_INTERACTIVE,
    SCREEN_NON_INTERACTIVE,
    KEYGUARD_HIDDEN,
    KEYGUARD_SHOWN,
    DEVICE_SHUTDOWN,
    DEVICE_STARTUP,
}

data class ScreenEvent(val timeMillis: Long, val type: ScreenEventType)

/**
 * Derives unlocked-screen time in a statistics day from the system's screen and
 * keyguard usage events. Events before [dayStartMillis] may be supplied to establish
 * whether the phone was already unlocked when the day began.
 */
object ScreenUsageEvents {
    fun unlockedMillis(
        events: List<ScreenEvent>,
        dayStartMillis: Long,
        nowMillis: Long,
    ): Long {
        var screenOn = false
        var keyguardLocked = true
        var unlocked = false
        var unlockedSince = 0L
        var total = 0L

        fun transition(timeMillis: Long) {
            val nowUnlocked = screenOn && !keyguardLocked
            if (nowUnlocked == unlocked) return
            if (nowUnlocked) {
                unlocked = true
                unlockedSince = timeMillis
            } else {
                unlocked = false
                total += overlap(unlockedSince, timeMillis, dayStartMillis, nowMillis)
            }
        }

        for (event in events) {
            if (event.timeMillis > nowMillis) break
            when (event.type) {
                ScreenEventType.SCREEN_INTERACTIVE -> {
                    screenOn = true
                    transition(event.timeMillis)
                }
                ScreenEventType.SCREEN_NON_INTERACTIVE -> {
                    screenOn = false
                    transition(event.timeMillis)
                }
                ScreenEventType.KEYGUARD_HIDDEN -> {
                    keyguardLocked = false
                    transition(event.timeMillis)
                }
                ScreenEventType.KEYGUARD_SHOWN -> {
                    keyguardLocked = true
                    transition(event.timeMillis)
                }
                ScreenEventType.DEVICE_SHUTDOWN -> {
                    screenOn = false
                    transition(event.timeMillis)
                }
                ScreenEventType.DEVICE_STARTUP -> {
                    screenOn = false
                    keyguardLocked = true
                    transition(event.timeMillis)
                }
            }
        }
        if (unlocked) {
            total += overlap(unlockedSince, nowMillis, dayStartMillis, nowMillis)
        }
        return total.coerceAtLeast(0L)
    }

    private fun overlap(start: Long, end: Long, rangeStart: Long, rangeEnd: Long): Long {
        val from = maxOf(start, rangeStart)
        val to = minOf(end, rangeEnd)
        return (to - from).coerceAtLeast(0L)
    }
}
