# MT5 PC Alarm – notes for Claude

Two parts: an Android app (Kotlin, no AndroidX, no dependencies) that rings an alarm, and a Windows
"bridge" (`pc/MT5PcAlarmBridge.cs`) that sends every MT5 `Alert(...)` on the PC to it. The owner asked
for this explicitly **instead of reading phone notifications** (MT Alarm, the sibling app, does that and
Play Protect blocked it). Never add a NotificationListenerService here.
The owner is a non-coder on a Xiaomi phone: explain manual steps plainly, Xiaomi-specific.

## Build

- App: no local Java/Android SDK. Edit → commit → push to `main` → GitHub Actions builds, tests and
  publishes a signed APK to Releases (`.../releases/latest/download/MT5-PC-Alarm.apk`). Same signing key
  and secrets as the owner's other apps; never regenerate the key. Two more secrets, `LINK_TOPIC` and
  `LINK_KEY`, are baked into `BuildConfig`; they must equal `%USERPROFILE%\MT5PcAlarm\link.txt` on the PC.
- Bridge: C# 5 (`csc.exe` from .NET Framework 4: no `$""`, no `?.`, no expression-bodied members).
  `pc/install.ps1` compiles it into `%USERPROFILE%\MT5PcAlarm` (not AppData: the Claude app's AppData
  writes are virtualised and invisible to Task Scheduler), registers the "MT5 PC Alarm bridge" task
  (at log-on + every 5 min, IgnoreNew; a mutex keeps one copy) and starts it. Re-run after any change.
  Keep install.ps1 ASCII-only (PowerShell 5.1).

## How it fits together

- Bridge: finds MT5 data folders (`%APPDATA%\MetaQuotes\Terminal\*\origin.txt` + `MQL5`), tails each
  newest `MQL5\Logs\yyyymmdd.log` (UTF-16LE; MT5 writes immediately, but Explorer's size/date lag) from
  its end, picks lines whose 5th tab field starts with `Alert: `, batches alerts within 2 s (≤5 per
  message), seals them and POSTs to `https://ntfy.sh/<topic>` with `Firebase: no`. Heartbeat on start,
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
- Every MT5 on the PC rings; per-MT5 switches in Settings. Only `Alert(...)` lines – not Print, not
  MT5's built-in price alerts (Toolbox → Alerts), not MT4.
