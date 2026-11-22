# MT5 PC Alarm – notes for Claude

Two parts: an Android app (Kotlin, no AndroidX, no dependencies) that rings an alarm, and "MT5 PC Alarm
for Windows" (`pc/`, a WinForms tray app, one .exe) that sends every MT5 `Alert(...)` on the PC to it. The owner asked
for this explicitly **instead of reading phone notifications** (MT Alarm, the sibling app, does that and
Play Protect blocked it). Never add a NotificationListenerService here.
The owner is a non-coder on a Xiaomi phone: explain manual steps plainly, Xiaomi-specific.

## Build

- App: no local Java/Android SDK. Edit → commit → push to `main` → GitHub Actions builds, tests and
  publishes a signed APK to Releases (`.../releases/latest/download/MT5-PC-Alarm.apk`). Same signing key
  and secrets as the owner's other apps; never regenerate the key. Two more secrets, `LINK_TOPIC` and
  `LINK_KEY`, are baked into `BuildConfig`; they must equal `%USERPROFILE%\MT5PcAlarm\link.txt` on the PC.
- Windows app: C# 5 (`csc.exe` from .NET Framework 4: no `$""`, no `?.`, no expression-bodied members),
  built by `pc/build.ps1` (Program, Bridge, AlertWindows, Installer, TrayApp, BakedLink + `app.ico`).
  CI job `windows-app` (windows-latest, after the APK job creates the release) writes LINK_TOPIC/LINK_KEY
  and the version into `BakedLink.cs`, builds, checks `--check-link`, and uploads
  `MT5-PC-Alarm-Windows.exe` to the same release. Keep `BakedLink.cs` empty in git. The .exe installs
  itself into `%USERPROFILE%\MT5PcAlarm\MT5PcAlarm.exe` (not AppData: the Claude app's AppData/registry
  writes are virtualised), registers the Task Scheduler task "MT5 PC Alarm" (log-on trigger only,
  `--autostart`), adds desktop + Start-menu shortcuts, and removes the old script version (task "MT5 PC
  Alarm bridge", MT5PcAlarmBridge.exe, "Test MT5 phone alarm" shortcut). Re-running a newer .exe updates
  (signals `Local\MT5PcAlarm.Quit`, waits, copies). For Claude: `pc/install.ps1` builds locally (uses
  link.txt) and runs `--install --quiet`, which starts it via `schtasks /Run` so it isn't Claude's child.
  Keep the .ps1 files ASCII-only (PowerShell 5.1). `--snapshot F.png` draws the window with sample data.

## How it fits together

- Bridge engine (`Bridge.cs`, engine 2.0) runs on a background thread of the tray app; restarts its loop
  after an exception; `GetStatus()` feeds the window/icon (Verdict: red = not linked or relay unreachable
  > 1 min, amber = no MT5 open / reconnecting / waiting, green otherwise); relay health = GET
  `/v1/health` once a minute when nothing was sent. Quit from the tray sends a `closed` heartbeat (the
  phone shows "PC app closed"); quitting for an update doesn't. 250 ms loop. **Instant path** (`AlertWindows.cs`): EnumWindows for `#32770`
  "Alert" dialogs of terminal64.exe processes, **hidden ones too** (closing the Alert window only hides it
  and its list keeps every alert since MT5 started; skipping hidden windows at start-up made old rows look
  new – "+4 more" bug, 2026-11-18); per window handle tracks LVM_GETITEMCOUNT of its
  SysListView32 and WM_GETTEXT of its Edit (= newest message). Row increase k → one alert with the Edit
  text and `more` = k−1 (source empty); windows open at start-up are a baseline. MT5's list cells can't
  be read (LVM_GETITEMTEXT returns 0 – owner-drawn), so only count + newest text. Sent at once (no grouping wait – owner chose speed; was 500 ms).
  **Log path** (every 4th tick): finds MT5 data folders (`%APPDATA%\MetaQuotes\Terminal\*\origin.txt` +
  `MQL5`), tails each newest `MQL5\Logs\yyyymmdd.log` (UTF-16LE) from its end, picks lines whose 5th tab
  field starts with `Alert: `. **MT5 buffers this log: lines reach disk 25–40 s after the alert**
  (measured 2026-11-18). `SkipAlreadySent` drops log alerts matching a window-sent text (same terminal,
  ≤10 min), sends those matching a text-unknown "+more" slot as `silent` (window time), and sends the
  rest normally (window missed). MT5 deletes old logs at start-up: a vanished previous file is skipped.
  Alerts are sealed and POSTed to `https://ntfy.sh/<topic>` with `Firebase: no`. Heartbeat on start,
  every 15 min and when the set of open terminal64.exe changes (checked each minute), with
  `state` "on"; a goodbye heartbeat (`sleep`/`shutdown`/`logoff`, 3 s timeout) from SystemEvents
  PowerModeChanged/SessionEnding, and an immediate one after resume. Resumes from `state.txt` if the last run
  was < 15 min ago. `--test` sends a test alert; `--vector F` writes the crypto test vector.
- Sealing: `m1.` + base64(iv16 | AES-256-CBC | HMAC-SHA256(iv|ct)); enc/mac keys = HMAC-SHA256(secret,
  "mt5pcalarm-enc"/"mt5pcalarm-mac"). `LinkTest` holds a vector made by the real bridge: if either side
  changes, regenerate it with `--vector` and update the test.
- App: `LinkService` (specialUse FGS, always on) holds a permanent partial wake lock: the owner wants
  rings in battery saver no matter what (2026-11-22), and socket/Handler timers stop while the CPU sleeps.
  Don't remove it to save battery without asking. Two ways in, both de-duplicated by message id:
  `Relay`'s stream (`GET /<topic>/json?since=last-120s`; keepalive 45 s; dead after 75 s silence; judged
  with elapsedRealtime; stuck attempts are abandoned by bumping `generation`, never waited for) and
  `Relay.poll` (`poll=1`, every minute). A message is saved as seen only after `Inbox` has handled it.
  `Watchdog` = exact alarm every minute (USE_EXACT_ALARM; unrestricted in Doze when exempt from battery
  optimisation): restarts the service, checks the stream, polls (receiver goAsync + wake lock), posts a
  Problem after 5 cut-off minutes. Not setAlarmClock (blocks whole-phone Doze, hijacks "next alarm").
  `AlertRules.outcome`: an alert from while the phone was on rings up to 12 h late; from while it was off,
  15 min; before first connection, never. Prefs/Diary live in device-protected storage (`Storage.of`, moves
  old prefs) and the service/receivers are directBootAware, so it rings before the first unlock.
  `Ringer` plays USAGE_ALARM until stopped / cut-off, falls back to `Siren` (synthesised; 1.0.6 was silent when no ringtone opened). `Health.evaluate` (pure,
  unit-tested) turns connection/backup/blocked, PC check-in/state (stale after 35 min), open MT5s, alarm
  switch/volume/DND/quiet hours and battery/data restrictions into one verdict for the status notification
  and main screen. `Diary` (kills with exit reason, blocks, gaps, saver, battery %) is what "Copy diagnostic
  report" copies: ask the owner for it before guessing about HyperOS.
- `tests/emulator/reliability.py` + workflow "Battery saver test" (branches except main): Android 16, 15%,
  saver, forced deep Doze, silent/stuck connection, kill, blocked internet, reboot, before unlock; fake
  relay and throwaway key. **Work on a branch and wait for it to be green before merging to main**
  (main publishes at once). It is stock Android: it can't prove HyperOS's own killing or blocking, nor
  real CPU suspend.
- ntfy.sh anonymous limits (checked 2026-11-18 via `/v1/account`): 250 messages/day per IP, messages
  kept 12 h, body ≤ 4096 bytes (bridge keeps plaintext ≤ 2800 bytes).

## Decisions (owner's choices / defaults)

- Rings 24/7: quiet hours exist but default off. Rings "until stopped", 5-minute default cut-off.
- Every MT5 on the PC rings; per-MT5 switches in Settings. Only `Alert(...)` – not Print, not MT4.
  MT5's built-in price alerts (Toolbox → Alerts) with action "Alert" probably show in the same Alert
  window and would now ring too (instant path only; not verified).
- Testing: `pc/test/run-test-alerts.ps1 [-Terminal X]` opens a closed spare MT5 (default Ultima Markets)
  with `/config` [StartUp] Script=MT5PcAlarmTest (1 alert, then 2 at once), then closes it. To keep the
  phone out of it, stop the installed app (single-instance mutex `Local\MT5PcAlarm`), run a copy with
  `--portable --autostart` next to a link.txt with a throwaway topic, subscribe to that topic, then
  `schtasks /Run /TN "MT5 PC Alarm"` to restart the real one. **Delete
  `%USERPROFILE%\MT5PcAlarm\state.txt` before that restart**: otherwise the real app resumes its logs
  from before the test and sends the test alerts to the phone (happened 2026-11-18 15:07).
