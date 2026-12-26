package com.me.keepmeout.schedule

/**
 * Rules for the countdowns that lead into a lock.
 *
 * A lock may only start from an unlocked screen when its countdown was on screen for its whole
 * length. Whenever that cannot be guaranteed (the app process was killed and came back, the
 * screen was locked in between, or the app learned about the lock late), the countdown starts
 * over instead of locking on what is left of it.
 */
object Countdown {

    /**
     * A countdown that starts this close to its full length still shows its first second in
     * full: the overlay rounds the remaining time up, so "30" stays on screen until one
     * second has actually elapsed.
     */
    const val FULL_TOLERANCE_MILLIS = 1000L

    /** A restarted lock still lasts at least this long, so restarting it means something. */
    private const val MIN_WINDOW_MILLIS = 60_000L

    /**
     * True when a countdown of [seconds] that ends at [deadlineMillis] can still be shown for
     * its whole length from [nowMillis]. A countdown of zero seconds needs no time at all.
     */
    fun isFull(deadlineMillis: Long, nowMillis: Long, seconds: Int): Boolean {
        if (seconds <= 0) return true
        return deadlineMillis - nowMillis >= seconds * 1000L - FULL_TOLERANCE_MILLIS
    }

    /**
     * The window that replaces an occurrence whose countdown could not be shown in full: it
     * starts one whole countdown of [seconds] from [nowMillis] and keeps the original
     * [endMillis].
     */
    fun restartedWindow(nowMillis: Long, seconds: Int, endMillis: Long?): ScheduleCalculator.Window {
        val start = nowMillis + seconds.coerceIn(0, 300) * 1000L
        val end = maxOf(endMillis ?: (start + MIN_WINDOW_MILLIS), start + MIN_WINDOW_MILLIS)
        return ScheduleCalculator.Window(ScheduleCalculator.MANUAL_ID, start, end)
    }
}
