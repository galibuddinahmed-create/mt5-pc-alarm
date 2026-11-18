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
- App: `LinkService` (specialUse FGS, always on) runs `Relay`: one HTTP stream `GET /<topic>/json?since=…`
  (last message time, or 35m on first run), 120 s read timeout (relay keepalive is 45 s), retry backoff,
  reconnect on network change, de-dupe by message id (`SeenIds`). `Inbox` (main thread) stores heartbeats
  and decides each alert with `AlertRules.outcome` (>15 min old or before first connection = no ring).
  `Ringer` plays USAGE_ALARM until stopped / cut-off. `Health.evaluate` (pure, unit-tested) turns
  connection, PC check-in/state (stale after 35 min), open MT5s, alarm switch/volume/DND/quiet hours,
  pop-up permission and battery optimisation into one verdict; it drives the permanent status
  notification (LinkService re-posts only on change: 60 s tick, screen on, volume/DND/block broadcasts)
  and the main screen checklist. `Watchdog` = exact alarm every 10 min (USE_EXACT_ALARM)
  that restarts the service, replaces a silent connection and posts a Problem after 2 failed checks.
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
