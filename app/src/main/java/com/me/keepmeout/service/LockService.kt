package com.me.keepmeout.service

import android.app.ActivityOptions
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.Service
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import com.me.keepmeout.BuildConfig
import com.me.keepmeout.R
import com.me.keepmeout.WhitelistHomeActivity
import com.me.keepmeout.data.AppPrefs
import com.me.keepmeout.data.LockPhase
import com.me.keepmeout.data.Schedule
import com.me.keepmeout.data.ScheduleType
import com.me.keepmeout.schedule.AlarmScheduler
import com.me.keepmeout.schedule.Countdown
import com.me.keepmeout.schedule.ScheduleCalculator
import com.me.keepmeout.ui.NotificationController
import com.me.keepmeout.ui.OverlayController
import com.me.keepmeout.util.PermissionState
import com.me.keepmeout.util.TimeText
import java.time.ZoneId
import kotlin.math.ceil

class LockService : Service() {

    private lateinit var prefs: AppPrefs
    private lateinit var alarms: AlarmScheduler
    private lateinit var overlay: OverlayController
    private lateinit var notifications: NotificationController
    private lateinit var keyguard: KeyguardManager
    private lateinit var power: PowerManager
    private lateinit var devicePolicy: DevicePolicyManager
    private val dialerPackage: String? by lazy {
        packageManager.resolveActivity(
            Intent(Intent.ACTION_DIAL),
            PackageManager.MATCH_DEFAULT_ONLY,
        )?.activityInfo?.packageName
    }
    private val inputMethodPackage: String? by lazy {
        try {
            val flat = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ComponentName.unflattenFromString(flat ?: "")?.packageName
        } catch (_: Exception) {
            null
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var receiverRegistered = false

    private var phase = LockPhase.IDLE
    private var activeUntilMillis = 0L
    private var warningStartMillis = 0L
    private var warningWindowStarts: Set<Long> = emptySet()
    private var nextStartMillis = 0L
    private var graceEndElapsed = 0L
    private var graceEndWall = 0L
    private var lockedAtElapsed = 0L
    private var lastError = ""
    private var lastSnapshot: ScheduleCalculator.Snapshot? = null
    private var tickerRunning = false
    private var tickerScheduled = false
    private var lastForegroundPollElapsed = 0L
    private var lastGameModePollElapsed = 0L
    private var lastGameNotificationElapsed = 0L
    private var lastPolledPackage: String? = null
    private var verifyCoveredApp = false
    private var whitelistActive = false
    private var whitelistUnlimited = false
    private var peekActive = false
    private var peekEndElapsed = 0L
    private var peekEndWall = 0L

    /** Deadline of the countdown shown after a game leaves game mode; 0 while holding. */
    private var gameCountdownEndMillis = 0L

    /**
     * True while the pre-lock countdown has been on screen without interruption since it still
     * had its whole length left. Only such a countdown may end in a lock; any other one starts
     * over, so the full countdown is always shown before the phone locks. It is deliberately
     * not persisted: a countdown that was interrupted by the process being killed has to be
     * shown again in full.
     */
    private var warningCountdownComplete = false

    /** The same for the countdown shown after a game leaves game mode. */
    private var gameCountdownComplete = false
    private val gamePackageCache = HashMap<String, Boolean>()
    private var stoppingIntentionally = false

    private val ticker = object : Runnable {
        override fun run() {
            tickerScheduled = false
            if (!tickerRunning) return
            when (phase) {
                LockPhase.WARNING -> {
                    val now = System.currentTimeMillis()
                    if (ensureFullWarningCountdown(now)) return
                    if (now >= warningStartMillis) {
                        reconcile()
                        return
                    }
                    if (isScreenUnlocked()) {
                        showWarningOverlay()
                    } else {
                        hideOverlay()
                    }
                    scheduleTick(250L)
                }

                LockPhase.GAME_HOLD -> {
                    val now = System.currentTimeMillis()
                    if (activeUntilMillis > 0 && now >= activeUntilMillis) {
                        reconcile()
                        return
                    }
                    if (!isScreenUnlocked()) {
                        // The screen is off or the keyguard is showing. resumeGameHold is
                        // called again from USER_PRESENT; no need to poll while locked.
                        // A countdown that went off screen has to be shown in full again.
                        hideOverlay()
                        gameCountdownComplete = false
                        tickerRunning = false
                        return
                    }
                    // The system game mode can end while the game stays in the foreground,
                    // and can resume while the countdown is running.
                    if (maybePollGameMode()) return
                    if (gameCountdownEndMillis > 0L) {
                        if (now >= gameCountdownEndMillis) {
                            if (!gameCountdownComplete) {
                                restartGameCountdown(now)
                                return
                            }
                            performLock()
                            render()
                            return
                        }
                        val remaining = (gameCountdownEndMillis - now).coerceAtLeast(0L)
                        showGameCountdownOverlay(remaining)
                        maybeRefreshGameNotification(remaining)
                        scheduleTick(250L)
                    } else {
                        scheduleTick(1000L)
                    }
                }

                LockPhase.GRACE -> {
                    val now = System.currentTimeMillis()
                    if (activeUntilMillis > 0 && now >= activeUntilMillis) {
                        reconcile()
                        return
                    }
                    maybePollForeground()
                    if (peekActive) {
                        val remaining = peekEndElapsed - SystemClock.elapsedRealtime()
                        if (remaining <= 0L) {
                            expireGrace()
                            return
                        }
                        if (isScreenUnlocked()) {
                            showGraceOverlay(remaining)
                        } else {
                            hideOverlay()
                        }
                        scheduleTick(250L)
                        return
                    }
                    if (!whitelistActive || whitelistUnlimited) {
                        scheduleTick(1000L)
                        return
                    }
                    val remaining = graceEndElapsed - SystemClock.elapsedRealtime()
                    if (remaining <= 0L) {
                        expireGrace()
                        return
                    }
                    if (isScreenUnlocked()) {
                        showWhitelistOverlay(remaining)
                    } else {
                        hideOverlay()
                    }
                    scheduleTick(250L)
                }

                else -> tickerRunning = false
            }
        }
    }

    private fun scheduleTick(delayMillis: Long) {
        if (tickerScheduled) return
        tickerScheduled = true
        handler.postDelayed(ticker, delayMillis)
    }

    private val showWhitelistHomeRunnable = Runnable {
        if (phase != LockPhase.GRACE ||
            !peekActive ||
            !isSessionActive(System.currentTimeMillis()) ||
            prefs.sessionWhitelistPackages.isEmpty()
        ) {
            return@Runnable
        }
        // A window-state event may have been missed while the whitelist app was brought
        // back from the background. Never cover it with the page in that case.
        val current = LockAccessibilityService.instance?.currentForegroundPackage()
        if (current != null && prefs.sessionWhitelistPackages.contains(current)) {
            onForegroundPackage(current)
            return@Runnable
        }
        val intent = Intent(this, WhitelistHomeActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
        }
        launchWhitelistHome(intent)
        if (verifyCoveredApp) {
            handler.removeCallbacks(verifyWhitelistHomeRunnable)
            handler.postDelayed(verifyWhitelistHomeRunnable, 600L)
        }
    }

    /**
     * If the page raced ahead of a whitelist app that was being brought back from the
     * background, the page can end up on top of it. Its window is still present directly
     * underneath; hand control back to that app instead of leaving the page in front.
     */
    private val verifyWhitelistHomeRunnable = Runnable {
        if (phase != LockPhase.GRACE || !peekActive) return@Runnable
        val windows = LockAccessibilityService.instance?.applicationWindowPackages().orEmpty()
        if (windows.firstOrNull() != packageName) return@Runnable
        val covered = windows.getOrNull(1) ?: return@Runnable
        if (prefs.sessionWhitelistPackages.contains(covered)) {
            Log.d(TAG, "whitelist page covered $covered; yielding")
            onForegroundPackage(covered)
        }
    }

    /**
     * After unlocking, the game's window may need a moment to come back to the front.
     * Re-check the hold shortly after USER_PRESENT so the game resuming does not look
     * like the user having left it.
     */
    private val gameHoldResumeRunnable = Runnable {
        if (phase != LockPhase.GAME_HOLD) return@Runnable
        if (!isSessionActive(System.currentTimeMillis())) {
            reconcile()
            return@Runnable
        }
        resumeGameHold(System.currentTimeMillis(), gameCountdownEndMillis)
        render()
    }

    /**
     * Android 14+ lets the sender explicitly allow a PendingIntent to start an activity
     * from the background. OEM launchers (ColorOS/OriginOS) are stricter than stock
     * Android, so use this path where it is available.
     */
    private fun launchWhitelistHome(intent: Intent) {
        // The accessibility service is bound by the system, which is one of the
        // exemptions from background activity-start restrictions on OEM ROMs.
        val accessibility = LockAccessibilityService.instance
        if (accessibility != null) {
            try {
                accessibility.startActivity(intent)
                return
            } catch (e: Exception) {
                Log.w(TAG, "Accessibility launch failed", e)
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pending = PendingIntent.getActivity(
                    this,
                    REQUEST_WHITELIST_HOME,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val options = ActivityOptions.makeBasic().apply {
                    setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    )
                }
                pending.send(options.toBundle())
            } else {
                startActivity(intent)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to open whitelist home", e)
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Log.d(TAG, "screen receiver: ${intent.action}")
            when (intent.action) {
                Intent.ACTION_USER_PRESENT -> onUserPresent()
                Intent.ACTION_SCREEN_OFF -> onScreenOff()
                Intent.ACTION_SCREEN_ON -> onScreenOn()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = AppPrefs(this)
        alarms = AlarmScheduler(this)
        overlay = OverlayController(this)
        notifications = NotificationController(this)
        keyguard = getSystemService(KeyguardManager::class.java)
        power = getSystemService(PowerManager::class.java)
        devicePolicy = getSystemService(DevicePolicyManager::class.java)
        stoppingIntentionally = false
        instance = this

        // Start foreground immediately so a startForegroundService() caller never times out.
        notifications.showIdle(null)

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        // Exported so system broadcasts (especially USER_PRESENT) reach this dynamic receiver.
        // These are protected system actions; other apps cannot spoof them.
        registerReceiver(screenReceiver, filter, Context.RECEIVER_EXPORTED)
        receiverRegistered = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ServiceActions.ACTION_START_MANUAL -> {
                startManual(intent.getIntExtra(ServiceActions.EXTRA_MINUTES, 0))
            }

            ServiceActions.ACTION_CANCEL_WARNING -> cancelWarning()

            ServiceActions.ACTION_POSTPONE_WARNING -> postponeWarning()

            ServiceActions.ACTION_POSTPONE_GAME_HOLD -> postponeGameHold()

            ServiceActions.ACTION_CANCEL_GAME_HOLD -> cancelGameHold()

            ServiceActions.ACTION_EXIT_LOCK_SESSION -> exitLockSession()

            ServiceActions.ACTION_GRACE_EXPIRED -> {
                if (phase == LockPhase.GRACE) expireGrace() else reconcile()
            }

            else -> reconcile()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::overlay.isInitialized) {
            overlay.onConfigurationChanged()
        }
        LockAccessibilityService.instance?.refreshStatusOverlay()
        if (::prefs.isInitialized && ::notifications.isInitialized) {
            render()
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Swiping the app away from recents can kill the app process on some OEM ROMs.
        // Keep a watchdog behind, and ask the system to restart the foreground service
        // right away if it does get detached.
        Log.d(TAG, "task removed; ensuring lock service stays alive")
        if (hasPendingWork()) {
            alarms.scheduleKeepalive()
            try {
                startForegroundService(
                    Intent(this, LockService::class.java).setAction(ServiceActions.ACTION_RECONCILE)
                )
            } catch (e: Exception) {
                Log.w(TAG, "Unable to restart LockService after task removal", e)
            }
        }
    }

    override fun onDestroy() {
        tickerRunning = false
        tickerScheduled = false
        handler.removeCallbacks(ticker)
        handler.removeCallbacks(showWhitelistHomeRunnable)
        handler.removeCallbacks(verifyWhitelistHomeRunnable)
        handler.removeCallbacks(gameHoldResumeRunnable)
        if (receiverRegistered) {
            try {
                unregisterReceiver(screenReceiver)
            } catch (_: Exception) {
                // Already unregistered.
            }
            receiverRegistered = false
        }
        hideOverlay()
        // If the process is being torn down while work is still pending, leave an alarm
        // that starts the service again. A normal stop (maybeStop) opts out.
        if (!stoppingIntentionally && hasPendingWork()) {
            try {
                alarms.scheduleKeepalive(3000L)
            } catch (e: Exception) {
                Log.w(TAG, "Unable to schedule revival alarm", e)
            }
        }
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun hasPendingWork(): Boolean {
        val now = System.currentTimeMillis()
        return prefs.hasEnabledSchedules() ||
            phase != LockPhase.IDLE ||
            prefs.phase != LockPhase.IDLE ||
            (prefs.committedEndMillis ?: 0L) > now ||
            (prefs.manualEndMillis ?: 0L) > now
    }

    private fun reconcile() {
        val now = System.currentTimeMillis()
        val zone = ZoneId.systemDefault()
        // Snapshot persisted state before this pass rewrites it. It is used to restore an
        // active session or a pending game hold after the app process was killed.
        val previousPhase = prefs.phase
        val persistedLockAt = prefs.stateLockAtMillis

        val previousSchedules = prefs.schedules
        val suppressed = prefs.suppressedStarts()
        val cleanedSchedules = previousSchedules.filterNot { schedule ->
            if (schedule.type != ScheduleType.ONCE) return@filterNot false
            val window = schedule.onceWindow(zone) ?: return@filterNot true
            window.second <= now || suppressed.contains(window.first)
        }
        val schedules = if (cleanedSchedules.size != previousSchedules.size) {
            prefs.saveSchedules(cleanedSchedules)
            cleanedSchedules
        } else {
            previousSchedules
        }

        prefs.pruneSuppressed(now)
        if ((prefs.manualEndMillis ?: Long.MAX_VALUE) <= now) prefs.clearManual()
        if ((prefs.committedEndMillis ?: Long.MAX_VALUE) <= now) prefs.clearCommitted()
        adoptReenabledSchedule(now, zone, schedules)

        val snapshot = ScheduleCalculator.snapshot(
            schedules = schedules,
            manualStartMillis = prefs.manualStartMillis,
            manualEndMillis = prefs.manualEndMillis,
            committedEndMillis = prefs.committedEndMillis,
            suppressedStarts = prefs.suppressedStarts(),
            preLockSeconds = prefs.preLockSeconds,
            nowMillis = now,
            zone = zone,
        )
        lastSnapshot = snapshot

        if (snapshot.active) {
            val snapshotEnd = snapshot.activeUntilMillis ?: (now + 1000L)
            val committed = prefs.committedEndMillis
            if (committed == null || committed <= now) {
                prefs.commitSession(maxOf(snapshotEnd, now + 1000L), prefs.graceSeconds)
                prefs.snapshotWhitelistForSession()
            } else if (snapshotEnd > committed) {
                prefs.extendCommitted(snapshotEnd)
            }
            if (prefs.sessionWhitelistRemainingMillis == -2L) {
                prefs.snapshotWhitelistForSession()
            }
            activeUntilMillis = prefs.committedEndMillis ?: snapshotEnd
            warningStartMillis = 0L
            warningWindowStarts = emptySet()

            // If the process was restarted in the middle of an active session, the in-memory
            // phase starts as IDLE. Detect that from the last published phase so we grant a
            // grace countdown instead of immediately re-locking the user's unlock.
            val wasAlreadyActive = previousPhase == LockPhase.LOCKED ||
                previousPhase == LockPhase.GRACE ||
                previousPhase == LockPhase.GAME_HOLD

            when (phase) {
                LockPhase.GRACE -> {
                    if (peekActive) {
                        if (!isScreenUnlocked()) {
                            cancelGrace()
                            phase = LockPhase.LOCKED
                        } else if (peekEndElapsed - SystemClock.elapsedRealtime() <= 0L) {
                            expireGrace()
                        }
                    } else if (!whitelistActive) {
                        phase = LockPhase.LOCKED
                        cancelGrace()
                    } else if (!isScreenUnlocked()) {
                        pauseWhitelistWindow()
                        phase = LockPhase.LOCKED
                    } else if (!whitelistUnlimited) {
                        val remaining = graceEndElapsed - SystemClock.elapsedRealtime()
                        if (remaining <= 0L) {
                            expireGrace()
                        }
                    }
                }

                LockPhase.LOCKED -> {
                    // USER_PRESENT normally starts the grace timer, but an Activity resume or
                    // screen-on reconcile can win the race. Never re-lock an unlocked phone
                    // here; give the user the configured grace countdown instead.
                    if (isScreenUnlocked() &&
                        SystemClock.elapsedRealtime() - lockedAtElapsed > 1000L
                    ) {
                        startGrace()
                    }
                }

                LockPhase.WARNING -> {
                    if (!isScreenUnlocked()) {
                        phase = LockPhase.LOCKED
                        cancelGrace()
                        warningCountdownComplete = false
                    } else if (ensureFullWarningCountdown(now)) {
                        // The countdown was not on screen for its whole length; it has been
                        // started over instead of locking on what was left of it.
                        return
                    } else {
                        warningCountdownComplete = false
                        if (!beginGameHoldIfNeeded()) {
                            performLock()
                        }
                    }
                }

                LockPhase.GAME_HOLD -> {
                    // Screen-on or a periodic reconcile while already holding.
                    resumeGameHold(now, gameCountdownEndMillis)
                }

                LockPhase.IDLE -> {
                    if (isScreenUnlocked()) {
                        when {
                            // The process was killed while holding for a game; restore it.
                            previousPhase == LockPhase.GAME_HOLD ->
                                resumeGameHold(now, persistedLockAt)

                            wasAlreadyActive -> startGrace()

                            beginGameHoldIfNeeded() -> Unit

                            // A missed scheduled start (the process was dead when it came
                            // due) must not lock without warning: show the full countdown
                            // first. With pre-lock = 0 there is nothing to show.
                            restartCountdown(now) -> return

                            else -> {
                                // A brand-new session start with pre-lock = 0 locks immediately.
                                performLock()
                            }
                        }
                    } else if (previousPhase == LockPhase.GAME_HOLD) {
                        // The process restarted while the screen was locked during a game
                        // hold. Keep the hold and decide again at USER_PRESENT.
                        phase = LockPhase.GAME_HOLD
                        gameCountdownEndMillis = persistedLockAt
                    } else {
                        phase = LockPhase.LOCKED
                        cancelGrace()
                    }
                }
            }
        } else {
            if (phase == LockPhase.GRACE && isScreenUnlocked()) {
                performLock()
            }
            activeUntilMillis = 0L
            gameCountdownEndMillis = 0L
            if (snapshot.warningStartMillis != null) {
                if (warningStartMillis != snapshot.warningStartMillis) {
                    warningCountdownComplete = false
                }
                phase = LockPhase.WARNING
                warningStartMillis = snapshot.warningStartMillis
                warningWindowStarts = snapshot.warningWindowStarts
                cancelGrace()
                if (ensureFullWarningCountdown(now)) return
            } else {
                phase = LockPhase.IDLE
                warningStartMillis = 0L
                warningWindowStarts = emptySet()
                warningCountdownComplete = false
                cancelGrace()
            }
        }

        nextStartMillis = snapshot.nextStartMillis ?: 0L
        alarms.schedule(snapshot, now)
        render()
        maybeStop()
    }

    private fun startManual(minutes: Int) {
        if (minutes !in 1..1440) {
            reconcile()
            return
        }
        if (phase != LockPhase.IDLE) {
            lastError = getString(R.string.session_busy)
            render()
            return
        }
        if (!PermissionState.canStart(this)) {
            lastError = getString(R.string.need_permissions)
            reconcile()
            return
        }
        val now = System.currentTimeMillis()
        val preLockMillis = prefs.preLockSeconds * 1000L
        val start = now + preLockMillis
        val end = start + minutes * 60_000L
        prefs.manualStartMillis = start
        prefs.manualEndMillis = end
        prefs.postponeFromManual = true
        prefs.clearCommitted()
        lastError = ""
        reconcile()
    }

    private fun cancelWarning() {
        if (canCancelPostponedManualLock()) {
            // A postponed "lock now" countdown is hidden; cancel the lock entirely.
            prefs.clearManual()
            lastError = ""
            hideOverlay()
            cancelGrace()
            reconcile()
            return
        }
        if (phase != LockPhase.WARNING) {
            reconcile()
            return
        }
        val snapshot = lastSnapshot
        if (snapshot == null) {
            reconcile()
            return
        }
        removeCanceledOneOffs(snapshot.warningWindowStarts)
        prefs.addSuppressedStarts(snapshot.warningWindowStarts)
        if ((prefs.manualStartMillis ?: 0L) > System.currentTimeMillis()) {
            prefs.clearManual()
        }
        phase = LockPhase.IDLE
        warningStartMillis = 0L
        warningWindowStarts = emptySet()
        lastError = ""
        cancelGrace()
        hideOverlay()
        reconcile()
    }

    /**
     * Push the pending lock back by the configured number of minutes. The occurrences
     * that triggered this warning are suppressed and replaced by a manual window that
     * starts later but keeps the original end time. This hides the countdown until
     * pre-lock seconds before the new start, when the warning appears again.
     */
    private fun postponeWarning() {
        if (phase != LockPhase.WARNING) {
            // The service may have been restarted while the warning was pending.
            reconcile()
            if (phase != LockPhase.WARNING) return
        }
        val snapshot = lastSnapshot
        val warningWindows = snapshot?.warningWindows.orEmpty()
        if (snapshot == null || warningWindows.isEmpty()) {
            reconcile()
            return
        }
        val now = System.currentTimeMillis()
        val minutes = prefs.postponeMinutes
        val scheduleStarts = warningWindows
            .filter { it.scheduleId != ScheduleCalculator.MANUAL_ID }
            .mapTo(LinkedHashSet()) { it.startMillis }
        if (scheduleStarts.isNotEmpty()) {
            prefs.addSuppressedStarts(scheduleStarts)
            // This lock came from a scheduled task; it cannot be cancelled while the
            // countdown is hidden (the task's own occurrence was suppressed instead).
            prefs.postponeFromManual = false
        }
        // Move the scheduled moment back by N minutes (not N minutes from now), so a
        // postpone tapped early in the countdown still delays the lock by N minutes.
        val scheduledStart = maxOf(snapshot.warningStartMillis ?: now, now)
        val newStart = scheduledStart + minutes * 60_000L
        // Keep the scheduled end; if the window is about to end, still lock long enough
        // for the postponement to mean something instead of silently skipping it.
        val newEnd = maxOf(
            snapshot.warningWindowEndMillis ?: (newStart + 60_000L),
            newStart + 60_000L,
        )
        prefs.manualStartMillis = newStart
        prefs.manualEndMillis = newEnd
        phase = LockPhase.IDLE
        warningStartMillis = 0L
        warningWindowStarts = emptySet()
        cancelGrace()
        hideOverlay()
        lastError = ""
        Toast.makeText(
            this,
            getString(R.string.postpone_applied, minutes),
            Toast.LENGTH_SHORT,
        ).show()
        reconcile()
    }

    /**
     * The pre-lock countdown may only end in a lock when it was on screen for its whole
     * length. Call this before showing it and before locking on it. When that is not the case
     * (the process was killed and came back, the screen was locked in between, or the app
     * learned about the lock late) the countdown is started over and true is returned, so the
     * caller must stop.
     */
    private fun ensureFullWarningCountdown(now: Long): Boolean {
        if (phase != LockPhase.WARNING) return false
        if (!isScreenUnlocked()) {
            // Nothing is on screen while the phone is locked, so nothing has been shown yet.
            warningCountdownComplete = false
            return false
        }
        if (warningCountdownComplete) return false
        if (Countdown.isFull(warningStartMillis, now, prefs.preLockSeconds)) {
            warningCountdownComplete = true
            return false
        }
        return restartCountdown(now)
    }

    /**
     * Replaces the occurrence that is due (or about to be) with a window that starts one whole
     * pre-lock countdown from now and keeps the original end, then reconciles. Returns false
     * when there is no countdown to show (pre-lock is 0) or nothing is pending.
     */
    private fun restartCountdown(now: Long): Boolean {
        if (prefs.preLockSeconds <= 0) return false
        val snapshot = lastSnapshot ?: return false
        if (!snapshot.active && snapshot.warningWindowStarts.isEmpty()) return false
        val manualStart = prefs.manualStartMillis
        val windowStarts = if (snapshot.active) {
            snapshot.activeWindowStarts
        } else {
            snapshot.warningWindowStarts
        }
        val scheduleStarts = windowStarts.filterTo(LinkedHashSet()) { it != manualStart }
        val window = Countdown.restartedWindow(
            now,
            prefs.preLockSeconds,
            if (snapshot.active) snapshot.activeUntilMillis else snapshot.warningWindowEndMillis,
        )
        if (scheduleStarts.isNotEmpty()) {
            prefs.addSuppressedStarts(scheduleStarts)
            // This lock came from a scheduled task; it cannot be cancelled while its
            // countdown is hidden (the task's own occurrence was suppressed instead).
            prefs.postponeFromManual = false
        }
        prefs.manualStartMillis = window.startMillis
        prefs.manualEndMillis = window.endMillis
        // The session has not started yet; it is committed again when the countdown ends.
        prefs.clearCommitted()
        phase = LockPhase.IDLE
        activeUntilMillis = 0L
        warningStartMillis = 0L
        warningWindowStarts = emptySet()
        warningCountdownComplete = false
        cancelGrace()
        hideOverlay()
        lastError = ""
        Log.d(TAG, "countdown was not on screen in full; restarting it to lock at ${window.startMillis}")
        reconcile()
        return true
    }

    /**
     * A schedule enabled while its own occurrence is already running used to stay idle
     * until the next occurrence. Turn that into an immediate countdown that locks until
     * the end of the current occurrence.
     */
    private fun adoptReenabledSchedule(now: Long, zone: ZoneId, schedules: List<Schedule>) {
        if (phase != LockPhase.IDLE) return
        // A manual window (lock now / a postponed lock) already owns the next lock.
        if (prefs.manualStartMillis != null) return
        val suppressed = prefs.suppressedStarts()
        val adopted = schedules.firstOrNull { schedule ->
            if (!schedule.enabled) return@firstOrNull false
            val window = schedule.windowContaining(now, zone) ?: return@firstOrNull false
            val (start, end) = window
            end > now &&
                start < schedule.enabledAtMillis &&
                schedule.enabledAtMillis <= now &&
                start !in suppressed
        } ?: return
        val (start, end) = adopted.windowContaining(now, zone) ?: return
        val newStart = now + prefs.preLockSeconds * 1000L
        prefs.addSuppressedStarts(listOf(start))
        prefs.manualStartMillis = newStart
        prefs.manualEndMillis = maxOf(end, newStart + 60_000L)
        Log.d(TAG, "schedule ${adopted.id} enabled inside its window; countdown to lock")
    }

    /**
     * User explicitly exits the current lock session from the app.
     * Active scheduled occurrences are suppressed for the rest of their window; the task
     * itself is kept and will run again at its next occurrence.
     */
    private fun exitLockSession() {
        // The one-tap exit is a development/testing tool only.
        if (!BuildConfig.DEBUG) return
        val now = System.currentTimeMillis()
        val snapshot = ScheduleCalculator.snapshot(
            schedules = prefs.schedules,
            manualStartMillis = prefs.manualStartMillis,
            manualEndMillis = prefs.manualEndMillis,
            committedEndMillis = prefs.committedEndMillis,
            suppressedStarts = prefs.suppressedStarts(),
            preLockSeconds = prefs.preLockSeconds,
            nowMillis = now,
            zone = ZoneId.systemDefault(),
        )
        if (!snapshot.active) {
            reconcile()
            return
        }

        Log.d(TAG, "exit lock session; suppress=${snapshot.activeWindowStarts}")
        removeCanceledOneOffs(snapshot.activeWindowStarts)
        prefs.addSuppressedStarts(snapshot.activeWindowStarts)
        prefs.clearManual()
        prefs.clearCommitted()

        phase = LockPhase.IDLE
        activeUntilMillis = 0L
        warningStartMillis = 0L
        warningWindowStarts = emptySet()
        cancelGrace()
        hideOverlay()
        lastError = ""
        reconcile()
    }

    private fun removeCanceledOneOffs(occurrenceStarts: Set<Long>) {
        if (occurrenceStarts.isEmpty()) return
        val current = prefs.schedules
        val remaining = Schedule.removeOneOffOccurrences(
            current,
            occurrenceStarts,
            ZoneId.systemDefault(),
        )
        if (remaining.size != current.size) {
            prefs.saveSchedules(remaining)
        }
    }

    private fun onUserPresent() {
        Log.d(
            TAG,
            "user present: phase=$phase active=$activeUntilMillis screenUnlocked=${isScreenUnlocked()} " +
                "committed=${prefs.committedEndMillis}",
        )
        val now = System.currentTimeMillis()
        // Per-unlock mode: each unlock grants a fresh whitelist budget. In total mode
        // the budget is shared by the whole lock session and must not be reset here.
        if (isSessionActive(now) && !prefs.sessionWhitelistTotalMode) {
            resetWhitelistForUnlock()
        }
        when (phase) {
            LockPhase.GRACE -> Unit
            LockPhase.WARNING -> if (!ensureFullWarningCountdown(now)) render()
            LockPhase.GAME_HOLD -> {
                if (isSessionActive(now)) {
                    handler.removeCallbacks(gameHoldResumeRunnable)
                    handler.postDelayed(gameHoldResumeRunnable, 500L)
                } else {
                    reconcile()
                    return
                }
            }

            LockPhase.LOCKED, LockPhase.IDLE -> {
                if (isSessionActive(now)) {
                    startGrace()
                } else {
                    reconcile()
                    return
                }
            }
        }
        if (phase == LockPhase.GRACE &&
            peekActive &&
            isSessionActive(System.currentTimeMillis())
        ) {
            showWhitelistHome()
        }
    }

    private fun resetWhitelistForUnlock() {
        if (prefs.sessionWhitelistRemainingMillis == -2L) {
            prefs.snapshotWhitelistForSession()
            return
        }
        prefs.setSessionWhitelistRemaining(prefs.sessionWhitelistDurationMillis)
    }

    /**
     * While the phone is unlocked during a lock session, show only the whitelisted apps.
     * The overlay permission makes this background activity start allowed on Android 10+.
     * The small delay lets the keyguard finish going away before the activity is started.
     */
    private fun showWhitelistHome(verifyCoveredApp: Boolean = false) {
        if (prefs.sessionWhitelistPackages.isEmpty()) return
        this.verifyCoveredApp = verifyCoveredApp
        handler.removeCallbacks(showWhitelistHomeRunnable)
        handler.removeCallbacks(verifyWhitelistHomeRunnable)
        handler.postDelayed(showWhitelistHomeRunnable, 300L)
    }

    private fun startGrace() {
        val now = System.currentTimeMillis()
        Log.d(TAG, "start peek: active=${isSessionActive(now)} unlocked=${isScreenUnlocked()}")
        if (!isSessionActive(now)) {
            reconcile()
            return
        }
        if (!isScreenUnlocked()) {
            reconcile()
            return
        }

        val snapshotEnd = lastSnapshot?.activeUntilMillis ?: 0L
        val committed = prefs.committedEndMillis
        if (committed == null || committed <= now) {
            prefs.commitSession(maxOf(snapshotEnd, now + 1000L), prefs.graceSeconds)
            prefs.snapshotWhitelistForSession()
        } else if (snapshotEnd > committed) {
            prefs.extendCommitted(snapshotEnd)
        }
        if (prefs.sessionWhitelistRemainingMillis == -2L) {
            prefs.snapshotWhitelistForSession()
        }
        activeUntilMillis = prefs.committedEndMillis ?: 0L
        if (activeUntilMillis <= now) {
            reconcile()
            return
        }

        startPeekWindow(now)
    }

    private fun startPeekWindow(now: Long) {
        val peekSeconds = prefs.graceSeconds.coerceIn(0, 300)
        lastError = ""
        cancelGrace()
        phase = LockPhase.GRACE
        peekActive = true
        peekEndElapsed = SystemClock.elapsedRealtime() + peekSeconds * 1000L
        peekEndWall = now + peekSeconds * 1000L
        if (peekSeconds <= 0) {
            val lastPackage = LockAccessibilityService.lastForegroundPackage
            if (lastPackage != null && prefs.sessionWhitelistPackages.contains(lastPackage)) {
                startWhitelistFromPeek()
            } else {
                performLock()
                render()
            }
            return
        }
        alarms.scheduleGraceSafety(peekEndWall)
        render()
    }

    private fun startWhitelistFromPeek() {
        if (phase != LockPhase.GRACE || !peekActive) return
        handler.removeCallbacks(showWhitelistHomeRunnable)
        if (prefs.sessionWhitelistRemainingMillis == -2L) {
            prefs.snapshotWhitelistForSession()
        }
        val whitelistRemaining = prefs.sessionWhitelistRemainingMillis
        cancelGrace()
        lastError = ""
        if (whitelistRemaining <= 0L) {
            performLock()
            render()
            hideWhitelistHome()
            return
        }
        val now = System.currentTimeMillis()
        phase = LockPhase.GRACE
        whitelistActive = true
        whitelistUnlimited = false
        graceEndElapsed = SystemClock.elapsedRealtime() + whitelistRemaining
        graceEndWall = now + whitelistRemaining
        alarms.scheduleGraceSafety(graceEndWall)
        render()
        // Entering a whitelisted app must win over a whitelist page that is about to be
        // shown (or is already showing) because of the exit animation/event delay.
        hideWhitelistHome()
    }

    private fun hideWhitelistHome() {
        handler.removeCallbacks(verifyWhitelistHomeRunnable)
        sendBroadcast(Intent(ServiceActions.ACTION_HIDE_WHITELIST_HOME).setPackage(packageName))
    }

    private fun startPeekAfterWhitelist() {
        if (phase != LockPhase.GRACE || !whitelistActive) return
        prefs.setSessionWhitelistRemaining(
            (graceEndElapsed - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        )
        val now = System.currentTimeMillis()
        cancelGrace()
        startPeekWindow(now)
        // Leaving a whitelisted app returns the user to the whitelist page, with the
        // normal grace countdown running underneath it.
        if (peekActive && isScreenUnlocked() && prefs.sessionWhitelistPackages.isNotEmpty()) {
            showWhitelistHome(verifyCoveredApp = true)
        }
    }

    private fun pauseWhitelistWindow() {
        if (!whitelistActive) return
        prefs.setSessionWhitelistRemaining(
            (graceEndElapsed - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        )
        cancelGrace()
    }

    private fun expireGrace() {
        if (phase != LockPhase.GRACE) return
        if (peekActive) {
            cancelGrace()
            performLock()
            render()
            return
        }
        if (!whitelistActive) return
        prefs.setSessionWhitelistRemaining(0L)
        cancelGrace()
        val now = System.currentTimeMillis()
        if (!isSessionActive(now)) {
            phase = LockPhase.IDLE
            reconcile()
            return
        }
        if (isScreenUnlocked()) {
            performLock()
        } else {
            phase = LockPhase.LOCKED
        }
        render()
    }

    private fun onScreenOff() {
        hideOverlay()
        // A countdown that goes off screen has to be shown in full again before it may lock.
        warningCountdownComplete = false
        gameCountdownComplete = false
        if (phase == LockPhase.GRACE) {
            if (whitelistActive) {
                pauseWhitelistWindow()
            } else {
                cancelGrace()
            }
            phase = LockPhase.LOCKED
        }
        render()
    }

    private fun onScreenOn() {
        reconcile()
    }

    private fun performLock() {
        var success = false
        val accessibility = LockAccessibilityService.instance
        if (accessibility != null) {
            try {
                success = accessibility.lockScreen()
            } catch (e: Exception) {
                Log.w(TAG, "Accessibility lock failed", e)
            }
        }
        if (!success && PermissionState.deviceAdminActive(this)) {
            try {
                devicePolicy.lockNow()
                success = true
            } catch (e: Exception) {
                Log.w(TAG, "Device admin lock failed", e)
            }
        }
        phase = LockPhase.LOCKED
        lockedAtElapsed = SystemClock.elapsedRealtime()
        lastError = if (success) "" else getString(R.string.notification_error_text)
        cancelGrace()
        hideOverlay()
    }

    /**
     * Called by the uninstall guard when a dangerous screen survived a back action.
     * Returns false when no protected session is active so the caller can fall back
     * to a direct GLOBAL_ACTION_LOCK_SCREEN.
     */
    fun lockFromGuard(): Boolean {
        if (!prefs.isProtectionSessionActive(System.currentTimeMillis())) return false
        // During the pre-lock warning the session has not started yet; back out of the
        // dangerous screen instead of locking early.
        if (prefs.phase == LockPhase.WARNING) return false
        performLock()
        render()
        return true
    }

    private fun render() {
        val now = System.currentTimeMillis()
        when (phase) {
            LockPhase.IDLE -> {
                hideOverlay()
                notifications.showIdle(
                    nextStartMillis.takeIf { it > now },
                    canCancelPostponedManualLock(now),
                )
            }

            LockPhase.WARNING -> {
                // An incomplete countdown is never shown: it is started over first.
                if (warningCountdownComplete && isScreenUnlocked()) {
                    showWarningOverlay()
                } else {
                    hideOverlay()
                }
                if (warningCountdownComplete) {
                    notifications.showWarning(warningStartMillis, prefs.postponeMinutes)
                } else {
                    notifications.showIdle(nextStartMillis.takeIf { it > now })
                }
            }

            LockPhase.GAME_HOLD -> {
                if (gameCountdownEndMillis > 0L) {
                    val remaining = (gameCountdownEndMillis - now).coerceAtLeast(0L)
                    if (isScreenUnlocked()) {
                        showGameCountdownOverlay(remaining)
                    } else {
                        hideOverlay()
                    }
                    notifications.showGameCountdown(
                        gameCountdownEndMillis,
                        ceil(remaining / 1000.0).toInt(),
                        prefs.postponeMinutes,
                    )
                } else {
                    hideOverlay()
                    notifications.showGameHold(AppPrefs.GAME_END_COUNTDOWN_SECONDS)
                }
            }

            LockPhase.LOCKED -> {
                hideOverlay()
                if (activeUntilMillis > now) {
                    notifications.showLocked(activeUntilMillis)
                } else {
                    notifications.showIdle(nextStartMillis.takeIf { it > now })
                }
            }

            LockPhase.GRACE -> {
                if (peekActive && isScreenUnlocked()) {
                    val remaining = (peekEndElapsed - SystemClock.elapsedRealtime())
                        .coerceAtLeast(0L)
                    showGraceOverlay(remaining)
                    notifications.showGrace(
                        peekEndWall,
                        ceil(remaining / 1000.0).toInt(),
                    )
                } else if (whitelistActive && isScreenUnlocked()) {
                    if (whitelistUnlimited) {
                        showWhitelistUnlimitedOverlay()
                        notifications.showWhitelistUnlimited(activeUntilMillis)
                    } else {
                        val remaining = (graceEndElapsed - SystemClock.elapsedRealtime())
                            .coerceAtLeast(0L)
                        showWhitelistOverlay(remaining)
                        notifications.showWhitelist(
                            graceEndWall,
                            remaining,
                            activeUntilMillis,
                        )
                    }
                } else {
                    hideOverlay()
                    if (activeUntilMillis > now) {
                        notifications.showLocked(activeUntilMillis)
                    } else {
                        notifications.showIdle(nextStartMillis.takeIf { it > now })
                    }
                }
            }
        }

        if (lastError.isNotBlank() && phase == LockPhase.LOCKED) {
            notifications.showError()
        }

        publishState()
        startTickerIfNeeded()
    }

    private fun showOverlay(title: String, subtitle: String) {
        val accessibility = LockAccessibilityService.instance
        if (accessibility != null && accessibility.showStatusOverlay(title, subtitle)) {
            // Do not leave a duplicate application overlay behind.
            overlay.hide()
        } else {
            overlay.show(title, subtitle)
        }
    }

    private fun hideOverlay() {
        LockAccessibilityService.instance?.hideStatusOverlay()
        overlay.hide()
    }

    private fun showWarningOverlay() {
        val seconds = ceil((warningStartMillis - System.currentTimeMillis()).coerceAtLeast(0L) / 1000.0)
            .toInt()
        showOverlay(
            getString(R.string.overlay_warning_title, seconds),
            getString(
                R.string.overlay_warning_subtitle_postpone,
                TimeText.full(this, warningStartMillis),
                prefs.postponeMinutes,
            ),
        )
    }

    private fun showGraceOverlay(remainingMillis: Long) {
        val seconds = ceil(remainingMillis.coerceAtLeast(0L) / 1000.0).toInt()
        val sessionRemaining = (activeUntilMillis - System.currentTimeMillis()).coerceAtLeast(0L)
        showOverlay(
            getString(R.string.overlay_grace_title, seconds),
            getString(R.string.overlay_grace_subtitle, TimeText.remaining(sessionRemaining)),
        )
    }

    private fun showGameCountdownOverlay(remainingMillis: Long) {
        val seconds = ceil(remainingMillis.coerceAtLeast(0L) / 1000.0).toInt()
        showOverlay(
            getString(R.string.overlay_game_title, seconds),
            getString(R.string.overlay_game_subtitle),
        )
    }

    private fun showWhitelistOverlay(remainingMillis: Long) {
        showOverlay(
            getString(
                R.string.overlay_whitelist_title,
                TimeText.remaining(remainingMillis),
            ),
            getString(
                R.string.overlay_whitelist_subtitle,
                TimeText.full(this, activeUntilMillis),
            ),
        )
    }

    private fun showWhitelistUnlimitedOverlay() {
        showOverlay(
            getString(R.string.overlay_whitelist_unlimited_title),
            getString(
                R.string.overlay_whitelist_subtitle,
                TimeText.full(this, activeUntilMillis),
            ),
        )
    }

    private fun startTickerIfNeeded() {
        tickerRunning = phase == LockPhase.WARNING ||
            phase == LockPhase.GAME_HOLD ||
            (phase == LockPhase.GRACE && peekActive) ||
            (phase == LockPhase.GRACE && whitelistActive && !whitelistUnlimited)
        if (!tickerRunning) {
            tickerScheduled = false
            handler.removeCallbacks(ticker)
            return
        }
        if (!tickerScheduled) {
            tickerScheduled = true
            handler.post(ticker)
        }
    }

    private fun cancelGrace() {
        handler.removeCallbacks(ticker)
        tickerRunning = false
        tickerScheduled = false
        gameCountdownEndMillis = 0L
        gameCountdownComplete = false
        if (graceEndElapsed > 0L || peekEndElapsed > 0L) alarms.cancelGraceSafety()
        graceEndElapsed = 0L
        graceEndWall = 0L
        peekEndElapsed = 0L
        peekEndWall = 0L
        peekActive = false
        whitelistActive = false
        whitelistUnlimited = false
    }

    /**
     * The system only sends window-state events for some transitions. Poll the topmost
     * application window as a fallback so bringing a whitelisted app back from the
     * background still resumes the whitelist budget (and so leaving an app starts the
     * grace page) even if the event was missed.
     */
    private fun maybePollForeground() {
        if (phase != LockPhase.GRACE) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastForegroundPollElapsed < 750L) return
        lastForegroundPollElapsed = now
        val packageName = LockAccessibilityService.instance?.currentForegroundPackage()
            ?: return
        if (packageName != lastPolledPackage) {
            lastPolledPackage = packageName
            Log.d(TAG, "foreground poll: $packageName")
        }
        onForegroundPackage(packageName)
    }

    /**
     * Called by the accessibility service when the foreground window changes.
     * During a peek any app can be used. Opening a whitelisted app starts the whitelist
     * budget. Leaving a whitelisted app starts another peek; if no whitelisted app is
     * opened within that peek, the phone locks.
     */
    fun onForegroundPackage(packageName: String?) {
        if (packageName.isNullOrBlank()) return
        if (phase == LockPhase.GAME_HOLD) {
            onGameHoldForeground(packageName)
            return
        }
        if (phase != LockPhase.GRACE) return
        if (peekActive) {
            if (prefs.sessionWhitelistPackages.contains(packageName)) {
                startWhitelistFromPeek()
            }
            return
        }
        if (!whitelistActive) return
        if (prefs.sessionWhitelistPackages.contains(packageName)) return
        if (isTransientSystemPackage(packageName)) return
        startPeekAfterWhitelist()
    }

    /**
     * When a lock becomes due while the system game mode is active, hold the lock back so
     * it does not interrupt a round. Ending game mode starts the 30-second countdown, which
     * runs to its end even if the game is opened again. A countdown that was not on screen
     * for its whole length starts over (see [resumeGameHold]).
     *
     * ColorOS/OnePlus publishes the system game mode state as a global setting. When that
     * setting is unavailable (other ROMs), the foreground game app is used instead.
     */
    private fun beginGameHoldIfNeeded(): Boolean {
        if (!prefs.gameDeferralEnabled) return false
        if (!isScreenUnlocked()) return false
        if (!isInGameMode(currentForegroundPackage())) return false
        Log.d(TAG, "deferring lock: game mode active")
        phase = LockPhase.GAME_HOLD
        gameCountdownEndMillis = 0L
        cancelGrace()
        return true
    }

    private fun resumeGameHold(now: Long, initialEnd: Long) {
        phase = LockPhase.GAME_HOLD
        if (!isScreenUnlocked()) {
            gameCountdownEndMillis = initialEnd
            gameCountdownComplete = false
            return
        }
        if (!prefs.gameDeferralEnabled) {
            // The switch was turned off while the lock was being held.
            lockAfterGameHold(now)
            return
        }
        when {
            // A countdown that has been on screen for its whole length keeps running, and is
            // one-way: opening the game again (which turns game mode back on) must not pause it.
            initialEnd > now && gameCountdownComplete -> gameCountdownEndMillis = initialEnd

            // Any other countdown was cut short (the process was killed, the screen was
            // locked, or it ran out while the app was not watching). Never finish on what is
            // left of it; show the whole countdown again instead.
            initialEnd > 0L -> {
                Log.d(TAG, "game countdown was not on screen in full; starting over")
                startGameCountdown()
            }

            isInGameMode(currentForegroundPackage()) -> gameCountdownEndMillis = 0L

            else -> startGameCountdown()
        }
    }

    /**
     * Starts the countdown that follows a game hold. Returns false when game deferral has been
     * switched off meanwhile; the caller then ends the hold through [lockAfterGameHold].
     */
    private fun startGameCountdown(): Boolean {
        if (!prefs.gameDeferralEnabled) return false
        gameCountdownEndMillis = System.currentTimeMillis() +
            AppPrefs.GAME_END_COUNTDOWN_SECONDS * 1000L
        gameCountdownComplete = true
        return true
    }

    /**
     * Shows the post-game countdown again from its first second, because it was not on screen
     * for its whole length and must not end in a lock on what is left of it.
     */
    private fun restartGameCountdown(now: Long) {
        Log.d(TAG, "game countdown was not on screen in full; starting over")
        if (startGameCountdown()) {
            render()
        } else {
            lockAfterGameHold(now)
        }
    }

    /**
     * Ends a game hold when no post-game countdown can be shown because game deferral was
     * switched off meanwhile. The lock still waits for a full pre-lock countdown. Returns true
     * because the hold state always changes here.
     */
    private fun lockAfterGameHold(now: Long): Boolean {
        if (restartCountdown(now)) return true
        performLock()
        render()
        return true
    }

    /** Refresh the static notification text; ColorOS does not render the chronometer. */
    private fun maybeRefreshGameNotification(remainingMillis: Long) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastGameNotificationElapsed < 1000L) return
        lastGameNotificationElapsed = now
        notifications.showGameCountdown(
            gameCountdownEndMillis,
            ceil(remainingMillis / 1000.0).toInt(),
            prefs.postponeMinutes,
        )
    }

    /**
     * Push the post-game countdown back by the configured minutes. The lock still ends at
     * the session end; if the postponed time would run past it, the session end is extended
     * just enough for the postponement to mean something.
     */
    private fun postponeGameHold() {
        if (phase != LockPhase.GAME_HOLD || gameCountdownEndMillis <= 0L) {
            // The service may have been restarted; reconcile and retry once.
            reconcile()
            if (phase != LockPhase.GAME_HOLD || gameCountdownEndMillis <= 0L) return
        }
        val minutes = prefs.postponeMinutes
        val now = System.currentTimeMillis()
        val newDeadline = maxOf(gameCountdownEndMillis, now) + minutes * 60_000L
        gameCountdownEndMillis = newDeadline
        val minimumEnd = newDeadline + 60_000L
        if (activeUntilMillis < minimumEnd) {
            prefs.extendCommitted(minimumEnd)
            activeUntilMillis = prefs.committedEndMillis ?: minimumEnd
        }
        lastGameNotificationElapsed = 0L
        Toast.makeText(this, getString(R.string.postpone_applied, minutes), Toast.LENGTH_SHORT).show()
        Log.d(TAG, "postponed game countdown by $minutes min; locking at $newDeadline")
        reconcile()
    }

    /** Cancel the current session from the post-game countdown (release builds included). */
    private fun cancelGameHold() {
        if (phase != LockPhase.GAME_HOLD) {
            reconcile()
            return
        }
        val now = System.currentTimeMillis()
        val snapshot = ScheduleCalculator.snapshot(
            schedules = prefs.schedules,
            manualStartMillis = prefs.manualStartMillis,
            manualEndMillis = prefs.manualEndMillis,
            committedEndMillis = prefs.committedEndMillis,
            suppressedStarts = prefs.suppressedStarts(),
            preLockSeconds = prefs.preLockSeconds,
            nowMillis = now,
            zone = ZoneId.systemDefault(),
        )
        if (snapshot.active) {
            removeCanceledOneOffs(snapshot.activeWindowStarts)
            prefs.addSuppressedStarts(snapshot.activeWindowStarts)
        }
        prefs.clearManual()
        prefs.clearCommitted()
        phase = LockPhase.IDLE
        activeUntilMillis = 0L
        warningStartMillis = 0L
        warningWindowStarts = emptySet()
        cancelGrace()
        hideOverlay()
        lastError = ""
        Toast.makeText(this, R.string.cancel_game_lock_applied, Toast.LENGTH_SHORT).show()
        Log.d(TAG, "cancelled game countdown session")
        reconcile()
    }

    /**
     * Returns true when the hold state changed (and therefore scheduled its own tick).
     */
    private fun onGameHoldForeground(packageName: String): Boolean {
        if (phase != LockPhase.GAME_HOLD) return false
        if (!isSessionActive(System.currentTimeMillis())) {
            reconcile()
            return true
        }
        // A running countdown is one-way; foreground/game-mode changes do not pause it.
        if (gameCountdownEndMillis > 0L) return false
        val explicit = systemGameModeActive()
        if (explicit != null) return applyGameModeState(explicit)
        // Fallback for ROMs without a game mode setting: system UI, the dialer and the
        // keyboard can appear on top during a call or while typing and must not end the
        // game hold.
        if (isTransientSystemPackage(packageName)) return false
        return applyGameModeState(isGamePackage(packageName))
    }

    /**
     * Applies a fresh game-mode observation to the hold state. Returns true when the hold
     * state changed (and therefore scheduled its own tick). A countdown that already runs
     * is never paused by entering game mode again.
     */
    private fun applyGameModeState(inGameMode: Boolean): Boolean {
        if (gameCountdownEndMillis > 0L) return false
        if (inGameMode) return false
        if (!startGameCountdown()) {
            return lockAfterGameHold(System.currentTimeMillis())
        }
        render()
        return true
    }

    private fun maybePollGameMode(): Boolean {
        if (phase != LockPhase.GAME_HOLD) return false
        // Only the hold needs polling; the countdown runs to its deadline regardless.
        if (gameCountdownEndMillis > 0L) return false
        val now = SystemClock.elapsedRealtime()
        if (now - lastGameModePollElapsed < 750L) return false
        lastGameModePollElapsed = now
        val explicit = systemGameModeActive()
        if (explicit != null) return applyGameModeState(explicit)
        val pkg = currentForegroundPackage() ?: return false
        if (isTransientSystemPackage(pkg)) return false
        return applyGameModeState(isGamePackage(pkg))
    }

    /**
     * Whether a game session is active. The system game mode setting is authoritative when
     * it exists, because it also covers ending game mode while the game stays in the
     * foreground. Otherwise the foreground game package is used.
     */
    private fun isInGameMode(foreground: String?): Boolean {
        val explicit = systemGameModeActive()
        if (explicit != null) return explicit
        return isGamePackage(foreground)
    }

    private fun systemGameModeActive(): Boolean? {
        val raw = try {
            Settings.Global.getString(contentResolver, SETTING_GAME_MODE)
        } catch (_: Exception) {
            null
        }
        return when (raw?.trim()?.lowercase()) {
            "1", "true" -> true
            "0", "false" -> false
            else -> null
        }
    }

    private fun currentForegroundPackage(): String? {
        val accessibility = LockAccessibilityService.instance ?: return null
        return accessibility.currentForegroundPackage()
            ?: LockAccessibilityService.lastForegroundPackage
    }

    private fun isGamePackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank() || pkg == packageName) return false
        return gamePackageCache.getOrPut(pkg) {
            try {
                val info = packageManager.getApplicationInfo(pkg, 0)
                (info.flags and ApplicationInfo.FLAG_IS_GAME) != 0 ||
                    info.category == ApplicationInfo.CATEGORY_GAME
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun isTransientSystemPackage(pkg: String): Boolean {
        if (pkg == "android" || pkg == "com.android.systemui") return true
        if (pkg == dialerPackage || pkg == inputMethodPackage) return true
        return pkg in SYSTEM_ALLOWED_PACKAGES
    }

    private fun publishState() {
        prefs.phase = phase
        prefs.stateLockAtMillis = if (phase == LockPhase.GAME_HOLD) {
            gameCountdownEndMillis
        } else {
            warningStartMillis
        }
        prefs.stateActiveUntilMillis = activeUntilMillis
        prefs.stateGraceEndElapsed = if (peekActive) peekEndElapsed else graceEndElapsed
        prefs.statePeekActive = peekActive
        prefs.stateNextStartMillis = nextStartMillis
        prefs.stateError = lastError
        sendBroadcast(Intent(ServiceActions.ACTION_STATE_CHANGED).setPackage(packageName))
    }

    private fun maybeStop() {
        if (phase == LockPhase.IDLE &&
            nextStartMillis == 0L &&
            prefs.manualStartMillis == null &&
            (prefs.committedEndMillis ?: 0L) <= System.currentTimeMillis()
        ) {
            stoppingIntentionally = true
            alarms.cancelAll()
            notifications.stopForeground()
            sendBroadcast(Intent(ServiceActions.ACTION_STATE_CHANGED).setPackage(packageName))
            stopSelf()
        }
    }

    /**
     * A "lock now" session that was postponed keeps a manual window pending while its
     * countdown is hidden. Unlike a postponed scheduled task, this can still be
     * cancelled from the app or the notification.
     */
    private fun canCancelPostponedManualLock(now: Long = System.currentTimeMillis()): Boolean =
        phase == LockPhase.IDLE &&
            prefs.postponeFromManual &&
            (prefs.manualStartMillis ?: 0L) > now &&
            (prefs.manualEndMillis ?: 0L) > now

    private fun isSessionActive(now: Long): Boolean {
        val committed = prefs.committedEndMillis ?: 0L
        if (committed > now) return true
        val snapshot = lastSnapshot ?: return false
        return snapshot.active && (snapshot.activeUntilMillis ?: 0L) > now
    }

    private fun isScreenUnlocked(): Boolean =
        power.isInteractive && !keyguard.isKeyguardLocked

    companion object {
        private const val TAG = "LockService"
        private const val REQUEST_WHITELIST_HOME = 3004

        /**
         * ColorOS/OnePlus system game mode state (1 while the system game mode is on).
         * Kept as a best-effort signal; when it is absent the foreground game package is
         * used instead.
         */
        private const val SETTING_GAME_MODE = "debug_gamemode_value"

        @Volatile
        var instance: LockService? = null
            private set

        private val SYSTEM_ALLOWED_PACKAGES = setOf(
            "com.android.systemui",
            "com.android.phone",
            "com.android.server.telecom",
            "com.android.telecom",
            "com.android.incallui",
            "com.android.dialer",
            "com.google.android.dialer",
            "com.oplus.dialer",
            "com.coloros.phone",
            "com.oplus.phone",
            "com.coloros.incallui",
            "com.oplus.incallui",
            "com.android.contacts",
            "com.google.android.contacts",
            "com.coloros.contacts",
            "com.oplus.contacts",
            "com.android.documentsui",
            "com.google.android.documentsui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.intentresolver",
        )
    }
}
