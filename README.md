# Keep Me Out

**English** | [中文](README.zh-CN.md)

Keep Me Out is a small, personal Android app that helps you use your phone less by enforcing timed lock periods. It uses the real system lock screen, exact alarms, an accessibility countdown overlay, and an emergency whitelist page that shows only the apps you allow during a lock session.

| Main screen | Whitelist page | Schedule editor |
| --- | --- | --- |
| <img src="docs/screenshots/main-en.png" width="280" alt="Keep Me Out main screen" /> | <img src="docs/screenshots/whitelist-home-en.png" width="280" alt="Whitelist apps page" /> | <img src="docs/screenshots/editor-en.png" width="280" alt="Schedule editor" /> |

## Features

- **Lock now** — choose a duration in minutes, show a configurable pre-lock countdown, then lock the phone for the full duration. The pre-lock countdown is not counted as lock time.
- **Scheduled locks** — weekly schedules (select Monday–Sunday; all seven means every day) or one-time schedules with a date and start/end time. If the end time is earlier than the start time, the window ends the next day. Multiple schedules can overlap.
- **Warning before scheduled locks** — a floating countdown starts `preLockSeconds` before the configured start, and the phone locks at the start time.
- **Postpone the countdown** — during the warning countdown, postpone the lock by N minutes (configurable under **Lock settings**) from the notification or the app. The countdown disappears and only reappears `preLockSeconds` before the new time, then locks. The session still ends at the original end time. A postponed **Lock now** session can still be cancelled from the status card or the notification while its countdown is hidden.
- **Full countdown before locking** — while the phone is unlocked, a lock only starts after its countdown has been on screen for the whole `preLockSeconds`. If the countdown could not be shown in full (the app process was killed and came back, the screen was locked in the middle of it, or the app noticed the lock late), the countdown starts over from the beginning instead of locking on the few seconds that are left. The lock waits until one complete countdown has run out. If the phone is already locked when the lock comes due, no countdown is needed. With **Countdown before locking** set to 0 there is nothing to show and the lock starts on time. Games are no exception: a lock that comes due while a game is in the foreground counts down and locks like any other app.
- **Re-enable inside the window** — if a schedule is turned on again while its own time window is already running, the countdown starts immediately instead of waiting for the next occurrence.
- **Survives swiping the app away** — the foreground service is revived by the system-bound accessibility service and a watchdog alarm after the app task is removed from recents, so an active lock session keeps re-locking. Force Stop in system settings still stops the app unless device admin is active.
- **Unlock grace** — every unlock during an active lock gives `graceSeconds` of use, then the phone locks again. This repeats until the session ends.
- **Whitelist page** — after unlocking during a lock session, a page opens automatically and shows only the whitelisted apps. Tap an app to open it; leaving that app returns to the whitelist page and restarts the grace countdown. The page closes when the lock session ends.
- **Emergency whitelist** — choose the allowed apps with **App list** and set **Whitelist duration** in minutes or seconds. **Limit total duration** controls how the duration is spent:
  - **Off** — every **unlock** grants a fresh whitelist duration. Leaving and re-entering a whitelisted app during the same unlock continues the remaining time.
  - **On** — one cumulative duration for the entire lock session, across unlocks. Once it is used up, opening a whitelisted app locks the phone again until the session ends.
- **Countdown overlay** — a small pill at the top of the screen shows the remaining time. It is drawn as an accessibility overlay so it stays visible over the system phone/contacts app, which can hide ordinary overlays. If accessibility is not enabled, it falls back to a normal display-over-other-apps overlay.
- **Daily usage time** — tracks how long normal apps have been in the foreground while the phone is unlocked today, matching the system's own screen-time definition: the launcher, System UI (notification shade etc.) and the Digital Wellbeing page do not count. The statistics day runs from 04:00 to 04:00 the next day and resets at 04:00. With **Usage access** granted, the total is read from the system's foreground-app and screen/keyguard events (Android `UsageStatsManager`), so it covers the full time since 04:00 — including before the app was installed and while the app process was dead; without it, the app falls back to its own live timer driven by the accessibility service's foreground app. The time is shown to the second (hours, minutes and seconds) in the top status card of the app and on the same line as the next lock time / current lock status in the persistent notification.
- **Persistent notification** — shows the next lock, current countdown, or session status together with today's usage time, and provides a **Whitelist apps** action during a session.
- **Cancel a warning** — before the lock starts, cancel that occurrence from the app or the notification.
- **One-time cleanup** — a one-time schedule is removed automatically after it finishes, or immediately when its only occurrence is cancelled or exited.
- **Language** — switch between Chinese and English in the app. The UI, date/day formats, notifications and overlay follow the choice and it is remembered.
- **Uninstall protection (opt-in)** — while a lock session is active, blocks uninstall entry points (Settings App info, the installer's uninstall confirmation, app-store uninstall sheets, and launcher long-press/drag uninstall) and the Device admin/Accessibility settings screens. It backs out of the screen first; if the screen survives, it locks the phone. Installing and updating apps is not affected. Requires accessibility and device admin.
- **No network access** — no INTERNET permission and no analytics.
- **Debug builds only** — the debug build also has a **Debug: exit this lock now** button. Release builds do not include it.

## Requirements

- Android 13 (API 33) or newer.
- A secure lock screen (PIN, pattern, or password). Swipe-only is not enough.
- Special access/permissions:
  - Notifications
  - Display over other apps (also used as the countdown fallback)
  - Accessibility service (recommended; used for locking, foreground-app detection, the countdown overlay and uninstall protection. It reads only the foreground app package for normal whitelist enforcement; only on uninstall or protection screens does it read on-screen text.)
  - Device admin (optional fallback for locking; required when uninstall protection is enabled. While active, Android blocks uninstall, force stop and clear data — all day, not only during lock sessions. May require PIN/pattern/password.)
  - Usage access (recommended; lets the app fill in today's usage since 04:00 from the system's records, including time before installation. Locking still works without it, but usage then only counts from app start.)
  - Battery optimization whitelist (recommended)
- Exact alarms: the app declares `USE_EXACT_ALARM`, intended for personal sideloading. It is granted at install and is not user-revocable.

## Build

Requirements: JDK 17 and Android SDK 35.

```bash
./gradlew testDebugUnitTest assembleRelease
```

APK outputs:

```text
app/build/outputs/apk/release/app-release.apk
app/build/outputs/apk/debug/app-debug.apk
```

## Install

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```

Use the debug APK for development if you want the debug exit button. The package name is `com.me.keepmeout`.

## First-time setup

Open the app and complete the rows in **Setup**:

1. **Notifications** — allow notifications.
2. **Display over other apps** — used as the fallback for the floating countdown.
3. **Secure lock screen** — set a PIN, pattern, or password.
4. **Accessibility** — enable **Keep Me Out Screen Lock**. It identifies the foreground app package to enforce the whitelist and reads screen text only on uninstall/protection screens. On Android 13+, if restricted settings appears, allow restricted settings from the app info menu first.
5. **Device admin** (optional fallback; required for uninstall protection) — note that it can require a PIN/pattern/password on every unlock.
6. **Usage access** (recommended) — tap **Enable** and allow Keep Me Out in the system usage access list. Today's usage then includes the full unlocked time since 04:00, even before the app was installed.
7. **Battery optimization** — add the app to the whitelist. On Xiaomi/Redmi, OPPO/OnePlus, vivo and similar devices, also allow autostart or background activity.
8. **Exact alarms** — normally available automatically; the app checks and reports any problem.
9. **Emergency whitelist** — choose the apps, set the duration, and decide whether to limit the total duration. On some OEM ROMs also allow **background pop-up** so the whitelist page can reopen reliably.
10. **Uninstall protection** — turn on **Prevent uninstall during locks** in the Protection section. It needs both accessibility and device admin; while a lock session is active, uninstall screens are intercepted and installs stay allowed.

For the first test, use short values: pre-lock **10 s**, grace **5 s**, and lock now **1 minute**.

## Usage

### Lock now

1. Enter the lock duration in minutes (for example, 29).
2. Optionally adjust **Countdown before locking**, **Allowed use after unlock**, and the emergency whitelist.
3. Tap **Start**.
4. The floating countdown appears. At zero, the real system lock screen is shown.
5. Each unlock grants the grace period and opens the whitelist page.
6. Tap a whitelisted app to use it. Leaving it returns to the whitelist page; the grace countdown continues and the phone locks again when it ends.
7. During a session, the notification's **Whitelist apps** action reopens the whitelist page.

If you postpone a **Lock now** countdown, the floating countdown is hidden for a while. A lock-now session can still be cancelled during that time from the status card or the notification; a scheduled lock only offers cancellation when its countdown appears again.

### Emergency whitelist

- Tap **App list** next to **App whitelist** and select the apps allowed during a lock session.
- Set **Whitelist duration**. Use the unit selector to enter minutes or seconds.
- **Limit total duration**:
  - **Off** — the duration applies to each unlock. Re-entering an app within the same unlock continues from the remaining time; a new unlock starts again.
  - **On** — the duration is shared by the whole lock session and across unlocks. When it runs out, entering a whitelisted app locks the phone again.
- Whitelist apps and duration are frozen once a lock session starts.

### Scheduled locks

- Tap **Add schedule**.
- Choose **Weekly** and select days, or **One-time** and pick a date plus start/end times.
- If the end time is earlier than the start time, the window ends on the next day.
- A warning appears `preLockSeconds` before the start; the phone locks at the start time.
- During the warning, **Cancel this lock** skips that occurrence; the schedule remains.
- During the warning, **Postpone N min** (also available from the notification) pushes the lock back. The countdown disappears and reappears before the new time; the session still ends at the original end time.
- If the schedule is turned on again while its time window is already running, the countdown starts immediately.
- A one-time schedule is removed after its end, or immediately if its only occurrence is cancelled/exited.

### Daily usage time

- The top status card shows **Today's usage (from 4:00): Xh XXm XXs**, updated every second.
- The notification status line is followed by **Today's usage Xh XXm XXs**, also updated every second.
- Counting rules: time only counts while the screen is unlocked and a normal app is in the foreground. It pauses on the launcher, notification shade and the Digital Wellbeing page, and does not count while the screen is off or showing only the lock screen. A statistics day starts at 04:00 and resets at 04:00 the next day.
- With **Usage access** granted, the app recomputes today's foreground-app total from the system's `UsageStatsManager` foreground-app (`ACTIVITY_RESUMED/PAUSED/STOPPED`) and screen/keyguard events on start, unlock and screen off, so time before installation and time while the app process was dead is included; the live in-app timer smooths the seconds in between.
- Without **Usage access**, recording runs in the app process (while the accessibility service or the lock foreground service is alive) and uses the accessibility service's foreground-window changes to tell whether a normal app is on screen. It checkpoints to disk every 5 seconds, so a process kill loses at most one interval, and time while the process was dead is not credited when it reconnects. Granting the permission in Setup and returning to the app fills the total in immediately. The system's own screen-time page updates with some delay, so its number can trail the live counter by a few minutes.

### Language

Tap **Language** and choose **中文** or **English**. The choice is stored by Android's per-app language setting and also appears in system app-language settings.

## Behavior details

- Lock duration starts after the phone actually locks; the pre-lock warning is not included.
- Today's usage counts only time when the screen is unlocked and a normal app is in the foreground: the live timer starts on `USER_PRESENT` (or `SCREEN_ON` while unlocked) with an app in front and pauses when the launcher, System UI or Digital Wellbeing comes to the front, or on `SCREEN_OFF`; the system backfill uses `SCREEN_INTERACTIVE` / `SCREEN_NON_INTERACTIVE` / `KEYGUARD_HIDDEN` / `KEYGUARD_SHOWN` plus `ACTIVITY_RESUMED` / `ACTIVITY_PAUSED` / `ACTIVITY_STOPPED`, intersecting foreground-app intervals with unlocked intervals and excluding the launcher (resolved via the HOME intent, skipping Settings' `FallbackHome`), `com.android.systemui` and Digital Wellbeing packages (such as `com.coloros.digitalwellbeing` and `com.google.android.apps.wellbeing`). The statistics day starts at 04:00 local time; a session that crosses 04:00 only contributes the time after 04:00 to the new day.
- A lock from an unlocked screen is always preceded by a complete countdown: it is shown from its first second and runs out on screen. A countdown that was cut short (process killed, screen locked in between, lock noticed late) is started over, so the lock happens one full countdown later. The session end time does not move. Re-locks after an unlock inside a session still use the short grace countdown.
- During an active session, every unlock gets `graceSeconds`; turning the screen off pauses the grace/whitelist timer.
- The whitelist page opens after each unlock during an active session and lists only the whitelisted apps. Pressing Back on the page does nothing; Home still goes to the launcher, because the page is not a replacement launcher.
- Whitelist timing:
  - **Limit total duration off**: each unlock gives a fresh duration. Leaving and re-entering an app during the same unlock continues the remaining time.
  - **Limit total duration on**: one cumulative duration for the entire lock session. It continues across unlocks, and when it is exhausted, entering a whitelisted app locks the phone again.
- The countdown is drawn with `TYPE_ACCESSIBILITY_OVERLAY` when the accessibility service is connected, so it stays visible over apps that hide ordinary overlays. Without accessibility, the normal overlay is used and may be hidden by the phone/contacts app.
- The accessibility service reads only the foreground app package for normal whitelist enforcement. When uninstall protection is enabled, it additionally reads on-screen text on Settings, installer, app-store and launcher windows to distinguish uninstall from install.
- At the end time, the app stops re-locking but **cannot unlock the phone automatically**. Unlock it normally.
- Once locked, changing or deleting schedules/settings does not shorten the current session.
- One-time schedules are cleaned from both saved data and the task list.
- The status bar shows the system alarm icon because exact alarms use `setAlarmClock`.
- The service is a foreground service; exact alarms and a battery whitelist keep it reliable.

## Known limitations

- This is a personal self-control tool. Without uninstall protection enabled, it does not resist uninstalling the app, disabling permissions, or Force Stop.
- Uninstall protection is a speed bump, not a security boundary. It is bypassed by safe mode, ADB (`dpm remove-active-admin` then `pm uninstall`), disabling accessibility over ADB, root, or a factory reset. Some OEM installers do not expose node text; the guard then fails open so installs are never blocked.
- While device admin is active, Android blocks uninstall, force stop and clear data **all day**, not only during lock sessions. Deactivation cannot be prevented — the app can only show a warning.
- Device admin mode may require a PIN/pattern/password on each unlock and may disable fingerprint for that unlock.
- `USE_EXACT_ALARM` fits personal sideloading. Google Play restricts it to alarm clock/timer/calendar use cases; for Play distribution, switch to `SCHEDULE_EXACT_ALARM` with a user grant.
- OEM battery managers can kill background services. Whitelist the app and enable autostart. After the app is swiped away from recents, the system-bound accessibility service and a watchdog alarm normally bring the lock service back; Force Stop (unless device admin is active) and disabling accessibility still stop enforcement.
- Some OEM ROMs (ColorOS/OriginOS/MIUI and similar) restrict background activity starts. Allow **background pop-up** for Keep Me Out so the whitelist page can reopen after leaving an app.
- The whitelist page is an entry page, not a kiosk. Pressing Home can still show the launcher.
- Special secure screens may hide even accessibility overlays.
- Changing the system clock can affect wall-clock schedules; the app reschedules on time/timezone changes.
- The app cannot auto-unlock the phone at session end.

## Project layout

```text
app/src/main/java/com/me/keepmeout/
  MainActivity.kt                 Main screen, permissions, lock now, whitelist settings, schedules, language
  WhitelistActivity.kt            App picker for the emergency whitelist
  WhitelistHomeActivity.kt        Whitelist-only page shown after unlock
  ScheduleEditActivity.kt         Weekly / one-time schedule editor
  data/AppPrefs.kt                Settings, schedules, session and suppression state
  data/Schedule.kt                Schedule model and JSON storage
  schedule/ScheduleCalculator.kt  Pure time-window calculation
  schedule/AlarmScheduler.kt      Exact warning/start/end alarms
  service/LockService.kt          Foreground service and lock/whitelist state machine
  service/LockAccessibilityService.kt  Lock action, foreground app detection, accessibility overlay
  service/UninstallGuard.kt       Pure uninstall-screen classification rules
  service/UninstallGuardController.kt  Accessibility interception and lock escalation
  admin/LockDeviceAdminReceiver.kt     Device admin warnings and tamper recording
  ui/OverlayController.kt         Fallback floating countdown
  ui/NotificationController.kt    Foreground notification and actions
  ui/ProtectionNotifier.kt        Alerts when protection is disabled during a lock
  usage/UsageDay.kt               Pure logic: 04:00 day boundary, cross-day split, totals
  usage/ScreenUsageEvents.kt      Pure logic: foreground-app usage time from system events
  usage/UsageTracker.kt           Unlock/foreground-app listener, system usage sync, 5 s checkpoint
```

## Tests

```bash
./gradlew testDebugUnitTest
```

Unit tests cover daily/weekly windows, overnight windows, one-time schedules, overlap, pre-lock boundaries, cancellation suppression, `enabledAt`, committed sessions, manual windows, one-time cleanup, uninstall-screen classification (install allowed, uninstall blocked, device-admin/accessibility screens blocked), the 04:00 usage-day boundary and cross-day split, and foreground-app usage calculation from system events (excluding launcher and Digital Wellbeing).

## License

[MIT](LICENSE) © 2026 21emerald
