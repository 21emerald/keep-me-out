package com.me.keepmeout.usage

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/**
 * Pure arithmetic for the daily phone-usage counter.
 *
 * A statistics day runs from 04:00 local time to 04:00 the next day. Usage is
 * accumulated while the screen is unlocked. The state is kept as a checkpoint:
 * [State.accumulatedMillis] is the settled total for [State.bucketStart], and an
 * optional running session starts at [State.activeStartWall]/[State.activeStartElapsed].
 * Durations use the monotonic elapsed clock; wall time decides which statistics day
 * a segment belongs to.
 */
object UsageDay {
    const val RESET_HOUR = 4
    private val resetTime: LocalTime = LocalTime.of(RESET_HOUR, 0)

    /** Start (epoch millis) of the statistics day that contains [wallMillis]. */
    fun bucketStart(wallMillis: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        val local = Instant.ofEpochMilli(wallMillis).atZone(zone)
        val date = if (local.toLocalTime() < resetTime) {
            local.toLocalDate().minusDays(1)
        } else {
            local.toLocalDate()
        }
        return date.atTime(resetTime).atZone(zone).toInstant().toEpochMilli()
    }

    /** Start of the statistics day after the one that contains [wallMillis]. */
    fun nextBucketStart(wallMillis: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        val start = Instant.ofEpochMilli(bucketStart(wallMillis, zone)).atZone(zone)
        return start.toLocalDate().plusDays(1).atTime(resetTime).atZone(zone).toInstant().toEpochMilli()
    }

    data class State(
        val bucketStart: Long,
        val accumulatedMillis: Long,
        val activeStartWall: Long,
        val activeStartElapsed: Long,
    ) {
        val active: Boolean get() = activeStartWall > 0L
    }

    /**
     * Usage in the statistics day that contains [nowWallMillis], including the running
     * session. A session that started before the 4:00 reset only contributes the part
     * after the reset.
     */
    fun usageMillis(
        state: State,
        nowWallMillis: Long,
        nowElapsedMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Long {
        val currentBucket = bucketStart(nowWallMillis, zone)
        val base = if (state.bucketStart == currentBucket) state.accumulatedMillis.coerceAtLeast(0L) else 0L
        if (!state.active) return base
        val elapsed = (nowElapsedMillis - state.activeStartElapsed).coerceAtLeast(0L)
        if (bucketStart(state.activeStartWall, zone) == currentBucket) {
            return base + elapsed
        }
        val afterBoundary = (nowWallMillis - currentBucket).coerceIn(0L, elapsed)
        return base + afterBoundary
    }

    /**
     * Rolls the running session into [State.accumulatedMillis] and moves the session
     * checkpoint to now. Usage from an earlier statistics day is dropped.
     */
    fun checkpoint(
        state: State,
        nowWallMillis: Long,
        nowElapsedMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): State {
        if (!state.active) return state
        val elapsed = (nowElapsedMillis - state.activeStartElapsed).coerceAtLeast(0L)
        val currentBucket = bucketStart(nowWallMillis, zone)
        val activeBucket = bucketStart(state.activeStartWall, zone)
        val base = if (state.bucketStart == currentBucket) state.accumulatedMillis.coerceAtLeast(0L) else 0L
        val added = if (activeBucket == currentBucket) {
            elapsed
        } else {
            (nowWallMillis - currentBucket).coerceIn(0L, elapsed)
        }
        return State(
            bucketStart = currentBucket,
            accumulatedMillis = base + added,
            activeStartWall = nowWallMillis,
            activeStartElapsed = nowElapsedMillis,
        )
    }

    /** Starts a session at now if one is not already running. */
    fun start(
        state: State,
        nowWallMillis: Long,
        nowElapsedMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): State {
        if (state.active) return state
        val currentBucket = bucketStart(nowWallMillis, zone)
        val accumulated = if (state.bucketStart == currentBucket) {
            state.accumulatedMillis.coerceAtLeast(0L)
        } else {
            0L
        }
        return State(
            bucketStart = currentBucket,
            accumulatedMillis = accumulated,
            activeStartWall = nowWallMillis,
            activeStartElapsed = nowElapsedMillis,
        )
    }

    /** Ends the running session and keeps its time in the current day's total. */
    fun stop(
        state: State,
        nowWallMillis: Long,
        nowElapsedMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): State {
        val settled = checkpoint(state, nowWallMillis, nowElapsedMillis, zone)
        return settled.copy(activeStartWall = 0L, activeStartElapsed = 0L)
    }
}
