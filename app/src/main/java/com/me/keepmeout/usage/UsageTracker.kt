package com.me.keepmeout.usage

import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageEventsQuery
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.me.keepmeout.util.PermissionState
import com.me.keepmeout.util.TimeText

/**
 * Tracks how long the phone has been unlocked during the current statistics day.
 *
 * Every unlock starts a session and turning the screen off ends it, so the total is
 * the time the screen was unlocked. The running session is checkpointed to disk every
 * few seconds so that a process kill loses at most one interval.
 *
 * When usage access is granted, the total for the current statistics day is also read
 * from the system's screen/keyguard usage events, so the time before the app was
 * installed or while its process was dead is included as well.
 */
object UsageTracker {
    private const val TAG = "UsageTracker"
    private const val PREFS_NAME = "keep_me_out_usage"
    private const val KEY_BUCKET_START = "bucket_start"
    private const val KEY_ACCUMULATED = "accumulated_millis"
    private const val KEY_ACTIVE_START_WALL = "active_start_wall"
    private const val KEY_ACTIVE_START_ELAPSED = "active_start_elapsed"
    private const val CHECKPOINT_INTERVAL_MILLIS = 5_000L

    /** Events are read this far before the 4:00 reset to learn whether it started unlocked. */
    private const val EVENT_LOOKBACK_MILLIS = 6L * 60 * 60 * 1000

    private lateinit var appContext: Context
    private var receiverRegistered = false
    private var initialized = false
    private var state = UsageDay.State(0L, 0L, 0L, 0L)
    private var checkpointScheduled = false
    private val handler = Handler(Looper.getMainLooper())

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_USER_PRESENT -> onUnlocked()
                Intent.ACTION_SCREEN_ON -> if (isUnlocked()) onUnlocked()
                Intent.ACTION_SCREEN_OFF -> onLocked()
            }
        }
    }

    private val checkpointer = object : Runnable {
        override fun run() {
            checkpointScheduled = false
            synchronized(this@UsageTracker) {
                if (!initialized || !state.active) return
                state = UsageDay.checkpoint(
                    state,
                    System.currentTimeMillis(),
                    SystemClock.elapsedRealtime(),
                )
                persist(apply = true)
            }
            scheduleCheckpoint()
        }
    }

    /**
     * Starts tracking for this process (if not already running) and registers the screen
     * receiver. Safe to call from any component that keeps the process alive.
     */
    fun attach(context: Context) {
        synchronized(this) {
            if (!receiverRegistered) {
                appContext = context.applicationContext
                try {
                    appContext.registerReceiver(
                        receiver,
                        IntentFilter().apply {
                            addAction(Intent.ACTION_USER_PRESENT)
                            addAction(Intent.ACTION_SCREEN_ON)
                            addAction(Intent.ACTION_SCREEN_OFF)
                        },
                        Context.RECEIVER_EXPORTED,
                    )
                    receiverRegistered = true
                } catch (e: Exception) {
                    Log.w(TAG, "Unable to register usage receiver", e)
                    return
                }
            }
            if (initialized) return
            initialized = true
            load()
            reconcile()
        }
    }

    /**
     * Re-reads the system usage events (for example after the user granted usage access)
     * so today's total immediately includes time from before the app started.
     */
    fun resync(context: Context) {
        attach(context)
        synchronized(this) {
            if (!initialized) return
            val nowWall = System.currentTimeMillis()
            val nowElapsed = SystemClock.elapsedRealtime()
            syncWithSystem(nowWall, nowElapsed, isUnlocked())
        }
    }

    private fun reconcile() {
        val nowWall = System.currentTimeMillis()
        val nowElapsed = SystemClock.elapsedRealtime()
        val unlocked = isUnlocked()
        if (syncWithSystem(nowWall, nowElapsed, unlocked)) return
        if (state.active) {
            // The process may have been dead while the phone was locked or used. Do not
            // credit the gap: if the screen is unlocked now, continue counting from now,
            // otherwise end the session at the last checkpoint.
            state = if (unlocked) {
                state.copy(activeStartWall = nowWall, activeStartElapsed = nowElapsed)
            } else {
                state.copy(activeStartWall = 0L, activeStartElapsed = 0L)
            }
        } else if (unlocked) {
            state = UsageDay.start(state, nowWall, nowElapsed)
        }
        persist(apply = false)
        if (state.active) scheduleCheckpoint()
    }

    @Synchronized
    private fun onUnlocked() {
        if (!initialized) return
        val nowWall = System.currentTimeMillis()
        val nowElapsed = SystemClock.elapsedRealtime()
        if (syncWithSystem(nowWall, nowElapsed, unlocked = true)) return
        if (state.active) return
        state = UsageDay.start(state, nowWall, nowElapsed)
        persist(apply = false)
        scheduleCheckpoint()
    }

    @Synchronized
    private fun onLocked() {
        if (!initialized) return
        val nowWall = System.currentTimeMillis()
        val nowElapsed = SystemClock.elapsedRealtime()
        if (syncWithSystem(nowWall, nowElapsed, unlocked = false)) return
        if (!state.active) return
        state = UsageDay.stop(state, nowWall, nowElapsed)
        persist(apply = false)
        unscheduleCheckpoint()
    }

    /**
     * Replaces the in-memory totals with the system's unlocked-screen time for the
     * current statistics day and restarts the live session from now. Returns false
     * when usage access is not granted or the system query fails, in which case the
     * live tracking keeps its own numbers.
     */
    private fun syncWithSystem(nowWall: Long, nowElapsed: Long, unlocked: Boolean): Boolean {
        val total = querySystemUsageMillis(nowWall) ?: return false
        state = UsageDay.State(
            bucketStart = UsageDay.bucketStart(nowWall),
            accumulatedMillis = total,
            activeStartWall = if (unlocked) nowWall else 0L,
            activeStartElapsed = if (unlocked) nowElapsed else 0L,
        )
        persist(apply = false)
        if (unlocked) scheduleCheckpoint() else unscheduleCheckpoint()
        return true
    }

    private fun querySystemUsageMillis(nowWall: Long): Long? {
        if (!PermissionState.usageAccessGranted(appContext)) return null
        val manager = appContext.getSystemService(UsageStatsManager::class.java) ?: return null
        val dayStart = UsageDay.bucketStart(nowWall)
        val queryStart = dayStart - EVENT_LOOKBACK_MILLIS
        return try {
            val usageEvents = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                val query = UsageEventsQuery.Builder(queryStart, nowWall)
                    .setEventTypes(
                        UsageEvents.Event.SCREEN_INTERACTIVE,
                        UsageEvents.Event.SCREEN_NON_INTERACTIVE,
                        UsageEvents.Event.KEYGUARD_HIDDEN,
                        UsageEvents.Event.KEYGUARD_SHOWN,
                        UsageEvents.Event.DEVICE_SHUTDOWN,
                        UsageEvents.Event.DEVICE_STARTUP,
                    )
                    .build()
                manager.queryEvents(query) ?: return null
            } else {
                manager.queryEvents(queryStart, nowWall) ?: return null
            }
            val events = ArrayList<ScreenEvent>()
            val event = UsageEvents.Event()
            while (usageEvents.hasNextEvent()) {
                usageEvents.getNextEvent(event)
                val type = when (event.eventType) {
                    UsageEvents.Event.SCREEN_INTERACTIVE -> ScreenEventType.SCREEN_INTERACTIVE
                    UsageEvents.Event.SCREEN_NON_INTERACTIVE -> ScreenEventType.SCREEN_NON_INTERACTIVE
                    UsageEvents.Event.KEYGUARD_HIDDEN -> ScreenEventType.KEYGUARD_HIDDEN
                    UsageEvents.Event.KEYGUARD_SHOWN -> ScreenEventType.KEYGUARD_SHOWN
                    UsageEvents.Event.DEVICE_SHUTDOWN -> ScreenEventType.DEVICE_SHUTDOWN
                    UsageEvents.Event.DEVICE_STARTUP -> ScreenEventType.DEVICE_STARTUP
                    else -> continue
                }
                events.add(ScreenEvent(event.timeStamp, type))
            }
            ScreenUsageEvents.unlockedMillis(events, dayStart, nowWall)
        } catch (e: Exception) {
            Log.w(TAG, "Unable to read system usage events", e)
            null
        }
    }

    /** Seconds of usage in the current statistics day, including the running session. */
    @Synchronized
    fun todaySeconds(): Long {
        if (!initialized) return 0L
        val millis = UsageDay.usageMillis(
            state,
            System.currentTimeMillis(),
            SystemClock.elapsedRealtime(),
        )
        return millis / 1000L
    }

    fun todayText(context: Context): String =
        TimeText.usageDuration(context, todaySeconds())

    @Synchronized
    fun isActive(): Boolean = initialized && state.active

    private fun scheduleCheckpoint() {
        if (checkpointScheduled || !state.active) return
        checkpointScheduled = true
        handler.postDelayed(checkpointer, CHECKPOINT_INTERVAL_MILLIS)
    }

    private fun unscheduleCheckpoint() {
        if (!checkpointScheduled) return
        checkpointScheduled = false
        handler.removeCallbacks(checkpointer)
    }

    private fun load() {
        val sp = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val bucket = sp.getLong(KEY_BUCKET_START, 0L)
        if (bucket == 0L) {
            state = UsageDay.State(UsageDay.bucketStart(System.currentTimeMillis()), 0L, 0L, 0L)
            return
        }
        state = UsageDay.State(
            bucketStart = bucket,
            accumulatedMillis = sp.getLong(KEY_ACCUMULATED, 0L),
            activeStartWall = sp.getLong(KEY_ACTIVE_START_WALL, 0L),
            activeStartElapsed = sp.getLong(KEY_ACTIVE_START_ELAPSED, 0L),
        )
    }

    private fun persist(apply: Boolean) {
        val editor = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putLong(KEY_BUCKET_START, state.bucketStart)
            .putLong(KEY_ACCUMULATED, state.accumulatedMillis)
            .putLong(KEY_ACTIVE_START_WALL, state.activeStartWall)
            .putLong(KEY_ACTIVE_START_ELAPSED, state.activeStartElapsed)
        if (apply) editor.apply() else editor.commit()
    }

    private fun isUnlocked(): Boolean {
        val power = appContext.getSystemService(PowerManager::class.java)
        val keyguard = appContext.getSystemService(KeyguardManager::class.java)
        return power.isInteractive && !keyguard.isKeyguardLocked
    }
}
