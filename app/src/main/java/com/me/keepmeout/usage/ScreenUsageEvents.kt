package com.me.keepmeout.usage

enum class ScreenEventType {
    SCREEN_INTERACTIVE,
    SCREEN_NON_INTERACTIVE,
    KEYGUARD_HIDDEN,
    KEYGUARD_SHOWN,
    ACTIVITY_RESUMED,
    ACTIVITY_PAUSED,
    ACTIVITY_STOPPED,
    DEVICE_SHUTDOWN,
    DEVICE_STARTUP,
}

data class ScreenEvent(
    val timeMillis: Long,
    val type: ScreenEventType,
    val packageName: String = "",
    val className: String = "",
)

/**
 * Derives time spent in normal foreground apps during a statistics day from the
 * system's usage events. It follows the same idea as the system's own screen-time
 * figure: time only counts while the screen is unlocked and an app is in the
 * foreground, and launcher / Digital Wellbeing packages are excluded by the caller.
 *
 * Events before [dayStartMillis] may be supplied to establish the screen, keyguard
 * and foreground-app state when the day began.
 */
object ScreenUsageEvents {
    fun unlockedMillis(
        events: List<ScreenEvent>,
        dayStartMillis: Long,
        nowMillis: Long,
    ): Long = unlockedIntervals(events, dayStartMillis, nowMillis)
        .sumOf { (start, end) -> end - start }

    fun appForegroundMillis(
        events: List<ScreenEvent>,
        dayStartMillis: Long,
        nowMillis: Long,
        excludedPackages: Set<String>,
    ): Long {
        val unlocked = unlockedIntervals(events, dayStartMillis, nowMillis)
        if (unlocked.isEmpty()) return 0L

        val activityCounts = HashMap<String, Int>()
        val packageCounts = HashMap<String, Int>()
        val packageSince = HashMap<String, Long>()
        val foregroundIntervals = ArrayList<ForegroundInterval>()

        fun resumed(event: ScreenEvent) {
            val pkg = event.packageName
            if (pkg.isBlank()) return
            val key = activityKey(pkg, event.className)
            val previous = activityCounts[key] ?: 0
            activityCounts[key] = previous + 1
            if (previous == 0) {
                val active = packageCounts[pkg] ?: 0
                packageCounts[pkg] = active + 1
                if (active == 0) packageSince[pkg] = event.timeMillis
            }
        }

        fun paused(event: ScreenEvent) {
            val pkg = event.packageName
            if (pkg.isBlank()) return
            val key = activityKey(pkg, event.className)
            val previous = activityCounts[key] ?: 0
            if (previous <= 0) return
            if (previous > 1) {
                activityCounts[key] = previous - 1
                return
            }
            activityCounts.remove(key)
            val active = packageCounts[pkg] ?: 0
            if (active <= 1) {
                packageCounts.remove(pkg)
                val since = packageSince.remove(pkg) ?: return
                if (event.timeMillis > since) {
                    foregroundIntervals.add(ForegroundInterval(since, event.timeMillis, pkg))
                }
            } else {
                packageCounts[pkg] = active - 1
            }
        }

        for (event in events) {
            if (event.timeMillis > nowMillis) break
            when (event.type) {
                ScreenEventType.ACTIVITY_RESUMED -> resumed(event)
                ScreenEventType.ACTIVITY_PAUSED, ScreenEventType.ACTIVITY_STOPPED -> paused(event)
                else -> Unit
            }
        }
        for ((pkg, since) in packageSince) {
            if (nowMillis > since) {
                foregroundIntervals.add(ForegroundInterval(since, nowMillis, pkg))
            }
        }

        var total = 0L
        for (interval in foregroundIntervals) {
            if (interval.packageName in excludedPackages) continue
            total += overlapWithUnlocked(interval.startMillis, interval.endMillis, unlocked)
        }
        return total
    }

    private data class ForegroundInterval(val startMillis: Long, val endMillis: Long, val packageName: String)

    private fun activityKey(packageName: String, className: String): String =
        "$packageName\u0000$className"

    private fun overlapWithUnlocked(
        startMillis: Long,
        endMillis: Long,
        unlocked: List<Pair<Long, Long>>,
    ): Long {
        var total = 0L
        for ((unlockedStart, unlockedEnd) in unlocked) {
            if (unlockedEnd <= startMillis) continue
            if (unlockedStart >= endMillis) break
            val from = maxOf(startMillis, unlockedStart)
            val to = minOf(endMillis, unlockedEnd)
            if (to > from) total += to - from
        }
        return total
    }

    private fun unlockedIntervals(
        events: List<ScreenEvent>,
        dayStartMillis: Long,
        nowMillis: Long,
    ): List<Pair<Long, Long>> {
        val intervals = ArrayList<Pair<Long, Long>>()
        var screenOn = false
        var keyguardLocked = true
        var unlocked = false
        var unlockedSince = 0L

        fun transition(timeMillis: Long) {
            val nowUnlocked = screenOn && !keyguardLocked
            if (nowUnlocked == unlocked) return
            if (nowUnlocked) {
                unlocked = true
                unlockedSince = timeMillis
            } else {
                unlocked = false
                addOverlap(intervals, unlockedSince, timeMillis, dayStartMillis, nowMillis)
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
                else -> Unit
            }
        }
        if (unlocked) {
            addOverlap(intervals, unlockedSince, nowMillis, dayStartMillis, nowMillis)
        }
        return intervals
    }

    private fun addOverlap(
        target: MutableList<Pair<Long, Long>>,
        start: Long,
        end: Long,
        rangeStart: Long,
        rangeEnd: Long,
    ) {
        val from = maxOf(start, rangeStart)
        val to = minOf(end, rangeEnd)
        if (to > from) target.add(from to to)
    }
}
