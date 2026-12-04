# MT5 PC Alarm – notes for Claude

Two parts: an Android app (Kotlin, no AndroidX of its own; only dependency Firebase Messaging) that rings
an alarm, and "MT5 PC Alarm for Windows" (`pc/`, a WinForms tray app, one .exe) that sends every MT5
`Alert(...)` on the PC to it. The owner asked
for this explicitly **instead of reading phone notifications** (MT Alarm, the sibling app, does that and
Play Protect blocked it). Never add a NotificationListenerService here.
The owner is a non-coder on a Xiaomi phone: explain manual steps plainly, Xiaomi-specific.

## Routes (owner's choice 2026-12-04: "use wifi as the base and firebase as backup")

Every PC message carries a random `"mid"`; the phone's `Delivery` acts on each mid once (whichever copy
is first; remembered only after `Inbox` handled it), logging "Alert came by X". The PC sends over Wi-Fi
if linked; the phone answers `{"type":"ack","mid":…}`; the Firebase copy goes only if no ack within
`AckWait` (2 s) – sending every alert both ways would mean high-priority FCM messages that show nothing,
which Google deprioritises. Not linked → Firebase at once. The ntfy.sh relay was retired 2026-12-05
(owner's choice once Firebase rang on the POCO; v1.0.18 was the last with it).
1. **Wi-Fi link** (`DirectLink.kt` / `pc/DirectLink.cs`, protocol in `tests/direct_reference.py`): the
   phone listens on TCP+UDP 47823 (MulticastLock only while unlinked); the PC broadcasts a search
   (255.255.255.255 + each subnet's broadcast), the phone answers unicast with its port, the PC connects
   out (no firewall change: Windows allows unicast answers to broadcasts and outbound TCP). Handshake with
   HMAC proofs from authKey = HMAC(secret,"mt5pcalarm-auth"); frames = 4-byte length + `m1.` sealed JSON;
   PC pings every 20 s, 50 s silence = dead; search every 15 s while unlinked (and on network change /
   wake). After linking the phone sends `hello` (app version + its FCM token); the PC sends a check-in
   over the link. Android 17 (targetSdk 37) needs runtime `ACCESS_LOCAL_NETWORK` (Setup step on API 37+).
2. **Firebase Cloud Messaging** (`Push.kt` / `pc/Fcm.cs`): owner's Firebase project `mt5-pc-alarm`
   (Spark), Android app registered; the phone app is set up from BuildConfig (secrets FCM_PROJECT_ID,
   FCM_APP_ID, FCM_API_KEY, FCM_SENDER_ID; no google-services plugin) and subscribes to topic
   `mt5pca-` + hex(HMAC(secret,"mt5pcalarm-push")[:16]). The PC signs in as service account
   `mt5-pc-alarm-sender@…` (role: FCM API Admin only; key pair made on the PC, public half uploaded, key
   id 4a559d2e…; private key in `%USERPROFILE%\MT5PcAlarm\fcm.json` + `fcm-key.pem` and secret
   FCM_SERVICE_ACCOUNT, baked into the exe as base64 `BakedLink.FcmKey`). Sends to the phone's token
   (learnt over Wi-Fi, saved in `push.txt`) else the topic; UNREGISTERED → back to the topic. Alerts
   HIGH priority, check-ins NORMAL, ttl 12 h, `direct_boot_ok` (else nothing arrives after a restart
   until the PIN is typed), data ≤ 4 KB (plaintext kept ≤ 2800 bytes). Google Play
   services receives them, so they arrive even when the phone blocks this app's own internet. Key
   417e1ec6… (made in the console, its file was lost by the browser pane) is unused.

## Build

- App: no local Java/Android SDK. Edit → commit → push to `main` → GitHub Actions builds, tests and
  publishes a signed APK to Releases (`.../releases/latest/download/MT5-PC-Alarm.apk`). Same signing key
  and secrets as the owner's other apps; never regenerate the key. Two more secrets, `LINK_TOPIC` and
  `LINK_KEY`, are baked into `BuildConfig`; they must equal `%USERPROFILE%\MT5PcAlarm\link.txt` on the PC.
- Windows app: C# 5 (`csc.exe` from .NET Framework 4: no `$""`, no `?.`, no expression-bodied members),
  built by `pc/build.ps1` (Program, Bridge, DirectLink, Fcm, AlertWindows, Installer, TrayApp, BakedLink
  + `app.ico`). CI job `windows-app` (windows-latest, after the APK job creates the release) writes
  LINK_TOPIC/LINK_KEY, the version and FcmKey into `BakedLink.cs`, builds, checks `--check-link` and
  `--selftest` (Wi-Fi proofs, push topic, seal/open vs fixed vectors also in `LinkTest`), and uploads
  `MT5-PC-Alarm-Windows.exe` to the same release. Keep `BakedLink.cs` empty in git. The .exe installs
  itself into `%USERPROFILE%\MT5PcAlarm\MT5PcAlarm.exe` (not AppData: the Claude app's AppData/registry
  writes are virtualised), registers the Task Scheduler task "MT5 PC Alarm" (log-on trigger only,
  `--autostart`), adds desktop + Start-menu shortcuts, and removes the old script version (task "MT5 PC
  Alarm bridge", MT5PcAlarmBridge.exe, "Test MT5 phone alarm" shortcut). Re-running a newer .exe updates
  (signals `Local\MT5PcAlarm.Quit`, waits, copies). For Claude: `pc/install.ps1` builds locally (uses
  link.txt) and runs `--install --quiet`, which starts it via `schtasks /Run` so it isn't Claude's child.
  Keep the .ps1 files ASCII-only (PowerShell 5.1). `--snapshot F.png` draws the window with sample data.

## How it fits together

- Bridge engine (`Bridge.cs`, engine 2.1) runs on a background thread of the tray app; restarts its loop
  after an exception; `GetStatus()` feeds the window/icon (Verdict: red = not linked, or no Wi-Fi link
  and Firebase unreachable > 1 min / not set up; amber = no MT5 open / reconnecting / waiting; green
  otherwise). Quit from the tray sends a `closed` heartbeat (the phone shows "PC app closed"); quitting
  for an update doesn't. 100 ms loop (logs every 10th tick). Firebase is a `Route` with its own queue and
  back-off (`Pump`, which also drops messages the phone acked and holds Wi-Fi-sent ones for `AckWait`);
  dry-run checked every 5 idle minutes for the status. `MT5PCA_VERBOSE=1` also logs each check-in. **Instant path** (`AlertWindows.cs`): EnumWindows for `#32770`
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
  Alerts are sealed and sent by `Queue` (Wi-Fi, then Firebase unless acked). Heartbeat on start,
  every 15 min and when the set of open terminal64.exe changes (checked each minute), with
  `state` "on"; a goodbye heartbeat (`sleep`/`shutdown`/`logoff`, 3 s timeout) from SystemEvents
  PowerModeChanged/SessionEnding, and an immediate one after resume. Resumes from `state.txt` if the last run
  was < 15 min ago. `--test` sends a test alert; `--vector F` writes the crypto test vector.
- Sealing: `m1.` + base64(iv16 | AES-256-CBC | HMAC-SHA256(iv|ct)); enc/mac keys = HMAC-SHA256(secret,
  "mt5pcalarm-enc"/"mt5pcalarm-mac"). `LinkTest` holds a vector made by the real bridge: if either side
  changes, regenerate it with `--vector` and update the test.
- App: `LinkService` (specialUse FGS, always on) runs the Wi-Fi listener and holds a permanent partial
  wake lock: the owner wants rings in battery saver no matter what (2026-11-22). Don't remove it to save
  battery without asking. Two ways in, de-duplicated by mid: `DirectLink` (Wi-Fi) and `PushService`
  (Firebase). `Net` = has internet / blocked for this app + network callback. `Watchdog` = exact alarm
  every minute (USE_EXACT_ALARM; unrestricted in Doze when exempt from battery optimisation): restarts the
  service and the listener, retries Firebase setup, posts a Problem after 5 minutes with neither a Wi-Fi
  link nor (internet + Firebase subscribed). Not setAlarmClock (blocks whole-phone Doze, hijacks "next
  alarm"). Health connection: Wi-Fi / Firebase / Firebase starting / no internet / service stopped.
  `AlertRules.outcome`: an alert from while the phone was on rings up to 12 h late; from while it was off,
  15 min; before first connection, never. Prefs/Diary live in device-protected storage (`Storage.of`, moves
  old prefs) and the service/receivers are directBootAware, so it rings before the first unlock.
  `Ringer` plays USAGE_ALARM until stopped / cut-off, falls back to `Siren` (synthesised; 1.0.6 was silent when no ringtone opened). `Health.evaluate` (pure,
  unit-tested) turns connection, PC check-in/state (stale after 35 min), open MT5s, alarm
  switch/volume/DND/quiet hours and battery/background restrictions into one verdict for the status notification
  and main screen. `Diary` (kills with exit reason, blocks, gaps, saver, battery %) is what "Copy diagnostic
  report" copies: ask the owner for it before guessing about HyperOS.
- `tests/emulator/reliability.py` + workflow "Battery saver test" (branches except main): Android 16, 15%,
  saver, forced deep Doze, kill, app internet blocked, airplane mode 2 min, reboot, before unlock, update
  from v1.0.18 (built from 8b9583a, its relay pointed at nothing); Wi-Fi ack/relink/wrong key/search;
  throwaway key. Prints a NOTE (not pass/fail) on how late a NORMAL check-in arrives in deep Doze.
  **Work on a branch and wait for it to be green before merging to main** (main publishes at once). It
  is stock Android: it can't prove HyperOS's own killing or blocking, nor real CPU suspend.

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
- Testing the Wi-Fi link / Firebase on the PC without the phone: a `--portable` copy has its own instance
  name (`Local\MT5PcAlarm.Portable`), so it can run next to the installed app (MT5 test alerts would
  still reach the phone through the installed app). `python tests/fake_phone.py --key <throwaway key>
  [--push-token T] [--no-pong] [--no-ack]` plays the phone on 127.0.0.1:47823; run the copy with
  `--direct-peer 127.0.0.1:47823` (`--test` then also links and sends over Wi-Fi). Put a copy of fcm.json
  next to it for Firebase (sends to the throwaway link's topic, which nobody listens on; delete the copy
  after). Verified 2026-12-04: handshake, check-in on link, pings, silence → redial, phone gone → down,
  bad token → topic; 2026-12-05 with `MT5PCA_VERBOSE=1`: acked check-in not sent by Firebase, unacked
  one sent by Firebase 2 s later.
- The emulator test also plays the PC over `adb forward tcp:47823` (Wi-Fi cases; the UDP search via
  `adb emu redir`) and sends real Firebase messages (secret FCM_SERVICE_ACCOUNT) to the throwaway
  link's topic and to the emulator's token from its hello.
