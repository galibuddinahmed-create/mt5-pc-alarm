# MT5 PC Alarm

Rings a loud alarm on your phone whenever **MetaTrader 5 on your PC** shows an alert. An alert is the
pop-up window an indicator or EA opens with `Alert(...)`. The alarm keeps ringing until you stop it.

The app **doesn't read your phone's notifications** and doesn't need the MetaTrader phone app. It gets
the alerts straight from your PC.

## How it works

```
                                              ┌─► straight over your Wi-Fi ───────┐
MT5 on the PC ──► MT5 PC Alarm (PC app) ──────┤   (phone on the PC's Wi-Fi)       ├──► MT5 PC Alarm app ──► ⏰
  Alert(...)       sees MT5's Alert window,   └─► Google's Firebase ──────────────┘    (phone): unlocks
                   locks each alert with          (anywhere else; sees only            the alert, rings
                   your private key               locked text)
```

- **On the PC**, **MT5 PC Alarm for Windows** (a small app with a bell icon by the clock) watches **every
  MT5** on the PC: Fusion Markets, FTMO, LiteFinance, Ultima Markets and City Traders Imperium. It starts
  automatically when you log in to Windows. It notices an alert two ways:
  - **Instantly**, from MT5's **Alert** pop-up window, which it checks 10 times a second. The phone gets
    the alert about 1 second after it pops up on the PC. If several alerts pop up at the same instant,
    the phone rings once and shows the newest one with **"+2 more"**. The window only shows the newest
    message, so the others' text follows about 30 seconds later, listed without ringing again.
  - **As a backup**, from each MT5's Experts log, where every alert appears as `Alert: …`. MT5 writes
    that log 25–40 seconds late, so it's only used to fill in the text of "+ more" alerts, and in case the
    window was ever missed. Then the alert still rings, just later.
- Each alert is **encrypted** with a key that only your PC and your copy of the app have, so nobody on the
  way can read it, and nobody else can send fake alerts. It travels one of two ways:
  - **Straight over your Wi-Fi** when the phone is on the same Wi-Fi as the PC: a fraction of a second,
    and it works even when the internet is down. The phone confirms it got it.
  - **Through Google's push service (Firebase)** when the phone is elsewhere, or didn't confirm within 2
    seconds. It reaches the phone anywhere it has internet, even in battery saver, usually within a second.
- **On the phone**, when an alert arrives, the app rings your alarm sound at
  alarm volume, even on silent, and vibrates. It keeps ringing until you:
  - tap **Stop alarm** on the notification, or
  - swipe the notification away, or
  - open the app.

  It stops by itself after 5 minutes. You can change this in Settings. An alert that arrives while it's
  ringing keeps it ringing.
- It rings **day and night**. Quiet hours are in Settings if you want them, but they're off.
- **If the phone was offline** (no signal, flight mode), alerts sent meanwhile arrive when it reconnects.
  Firebase keeps them for 12 hours. An alert from while the phone was switched on rings however late.
  From while it was switched off, only the last 15 minutes ring.
- The main screen shows the last alerts and whether each one rang. Settings has a switch for each MT5.
- **Battery saver and low battery:** the app keeps the phone's processor awake (the screen stays off) so
  the Wi-Fi link answers at once, and Firebase wakes the phone for an alert even in deep sleep. If the
  phone closes the app, a check every minute starts it again. This uses some extra battery. If for 5
  minutes the phone has neither a Wi-Fi link to the PC nor internet, you get a **Problem** notification.
- Away from the PC's Wi-Fi it can't ring with no internet (it rings when internet is back). It can't ring
  in **Ultra battery saver**, or after **Force stop** until you open the app again.

Alerts only come while the PC is on and logged in; when the phone isn't on its Wi-Fi, the PC needs
internet too. If the PC sleeps, nothing comes until it wakes.

## The status notification: is it ready to ring?

The app keeps one permanent notification, which also keeps Android from putting it to sleep. Its title
tells you at a glance whether an MT5 alert would ring right now. The status-bar icon is a bell when all is
well and a ⚠ triangle when something needs a look.

| Title | Meaning |
|---|---|
| ✅ Ready – MT5 alerts will ring | Connected, PC on, an MT5 open, alarm can sound. |
| ✅ Ready – 1 warning | Ready, but something may stop it later (e.g. battery optimisation is on). |
| ⚠️ Phone ready – PC asleep / PC shut down / logged off on PC | The PC said goodbye. Nothing can come until it's back. |
| ⚠️ Phone ready – PC offline? | The PC hasn't checked in for over 35 minutes. |
| ⚠️ Phone ready – no MT5 open | The PC is on, but no MT5 is running on it. |
| 🌙 Quiet hours until 07:00 | Alerts are listed but don't ring (only if you switched quiet hours on). |
| ❌ Won't ring – alarms switched off / alarm volume is 0 / Do Not Disturb | An alert would arrive but stay silent. |
| ⏳ Connecting – not ready yet | Away from the PC's Wi-Fi and Google's Firebase isn't set up yet (normally a few seconds after installing). |
| ❌ Not connected – no internet | Away from the PC's Wi-Fi and offline. Alerts sent meanwhile arrive later (up to 12 hours). |

Pull the notification down to see the whole checklist and your last alert, for example:

```
✅ Connected to your PC over Wi-Fi – alerts are instant
✅ PC on – linked over Wi-Fi
✅ MT5 open: Fusion Markets
✅ Alarm ready – alarm volume 5 of 7
✅ Backup through Google (Firebase) ready
Last alert: 10:35 · Fusion Markets · SmaEngulfScanner – rang
```

Away from the PC's Wi-Fi the first line reads "Connected through Google (Firebase) – alerts in a second
or two" and the PC line shows its last check-in.

The main screen shows the same checklist, with what to do about anything that isn't ✅. The status updates
every minute, as soon as you turn the screen on, and when the volume or Do Not Disturb changes.

The PC checks in every 15 minutes and straight away when an MT5 opens or closes. When the PC goes to
sleep, shuts down or you log off, it tells the phone just before. If that last message can't get out in
time, the phone shows "PC offline?" after 35 minutes without a check-in.

## Getting the apps

You don't build anything yourself. Every time the code changes, GitHub builds both apps and puts them on
this repository's **Releases** page. Make sure you're logged in to github.com, because the repository is
private. These links always download the newest version:

- Phone: **<https://github.com/galibuddinahmed-create/mt5-pc-alarm/releases/latest/download/MT5-PC-Alarm.apk>**
- PC: **<https://github.com/galibuddinahmed-create/mt5-pc-alarm/releases/latest/download/MT5-PC-Alarm-Windows.exe>**

Both have your private link key built in, so they find each other with no setup. Keep them to yourself.

## Installing it on a PC (any Windows 10 or 11 PC)

1. Download **MT5-PC-Alarm-Windows.exe** from the link above and double-click it.
2. Windows may say **"Windows protected your PC"**, because the app isn't from a known publisher. Click
   **More info**, then **Run anyway**.
3. Click **Yes** to install. It puts itself in `C:\Users\<you>\MT5PcAlarm`, starts when you log in to
   Windows, and adds an **MT5 PC Alarm** icon to the desktop and the Start menu. Nothing else needs
   installing.
4. Its window opens, and a **bell icon** appears by the clock (click **^** if it's hidden there). Click
   **Send a test alarm to my phone**.

To **update**, download the newest .exe and double-click it the same way. To move to a **new PC**, install it
there, then on the old PC remove it:

```powershell
& "$env:USERPROFILE\MT5PcAlarm\MT5PcAlarm.exe" --uninstall
```

### The bell icon by the clock

| Bell | Meaning |
|---|---|
| Green | Sending MT5 alerts to your phone; at least one MT5 is open. |
| Amber | Needs a look: no MT5 open, reconnecting, or alerts waiting to be sent. |
| Red | Alerts can't reach your phone (no internet), or this copy isn't linked. |

Click the bell to open the window. It shows the status, your MT5s (open or closed), the alerts it sent and
how, the **Send a test alarm to my phone** button, and **Start when I log in to Windows**. Closing the
window keeps the app running. To stop it, right-click the bell and choose **Quit**. Your phone then shows
"PC app closed".

## Installing it on your Xiaomi / Redmi / POCO phone

1. Open the downloaded APK: tap the download notification, or find it in **File Manager → Downloads**.
2. If you see "For your security, your phone is not allowed to install unknown apps from this source", tap
   **Settings**, switch on **Allow from this source**, and go back.
3. Xiaomi or Play Protect may warn that it's an unknown app. Tap **Continue**, **More details → Install
   anyway** or **Install anyway**. You may have to wait a few seconds for the button to unlock. The app
   asks for no sensitive permissions, so Play Protect shouldn't block it outright, unlike MT Alarm.
4. Tap **Install**, then **Open**.

Updates: install a newer APK the same way, right over the old one. Your settings are kept.

## First launch

The app opens a **Phone setup** checklist. Do every step:

1. **Allow notifications.**
2. **Turn off battery optimisation**, and choose **Allow** in the pop-up.
3. **Autostart**: switch it on for MT5 PC Alarm.
4. **Battery saver → No restrictions.** The most important one for low battery. In the phone's own
   battery saver settings, set any "switch off data / Wi-Fi / clear memory when locked" options to Never.
   Also allow **background data** and **unrestricted data**.
5. **Notification settings → MT5 alarms**: switch on Floating notifications and Lock screen notifications.
6. **Lock the app in Recents**: open recent apps, press and hold its card, then tap the lock 🔒.
7. Make sure the **alarm volume** isn't at zero.

Then tap **Done**.

## Test checklist

- [ ] Press **Test alarm** in the phone app. It should ring until you press **Stop alarm**.
- [ ] On the PC, click the bell by the clock, then **Send a test alarm to my phone**. Within a few seconds
      the phone should ring and show "Test alarm from your PC".
- [ ] Lock the phone and leave it for 15 minutes. Send the test again. It should still ring.
- [ ] Restart the phone and don't open the app. After a minute or two, send the test again. It should still
      ring.
- [ ] Wait for a real alert from one of your indicators, or run the MT5 test below. The phone rings about a
      second after the alert pops up on the PC.

## If it doesn't ring

- **The phone app's top line isn't ✅**: follow what it says. Go through the Phone setup guide again,
  especially Autostart, Battery saver and Lock in Recents.
- **The phone says your PC last checked in a long time ago, or "PC app closed"**: on the PC, look for the
  bell by the clock. If it isn't there, double-click **MT5 PC Alarm** on the desktop. If it's red or amber,
  click it: the window says what's wrong.
- **The alert is listed but says "didn't ring"**: the line under it says why: alarms switched off, quiet
  hours, that MT5 switched off in Settings, or it arrived too late.
- **It rang but you heard nothing**: the alarm volume is at zero.

- **It didn't ring and you don't know why**: in the phone app, tap **Copy diagnostic report** (at the
  bottom of the main screen) and paste it to Claude. It shows whether the phone killed the app or blocked
  its internet, and at what battery level.

## Testing with a real MT5 alert

Real alerts can be hours apart, so there's a test that makes MT5 show alerts on demand. It opens a
**spare** MT5 (Ultima Markets by default; it must be one that's closed), runs a small script that shows
one alert, then two at the same instant, and closes that MT5 again. The script doesn't trade. Your phone
rings once for the first alert, then once for the pair ("+1 more"). About 30 seconds later the second
alert of the pair is listed without ringing.

```powershell
powershell -ExecutionPolicy Bypass -File "$env:USERPROFILE\OneDrive\Desktop\mt5-pc-alarm\pc\test\run-test-alerts.ps1"
```

Add `-Terminal "LiteFinance"` to use a different closed MT5. The **Send a test alarm to my phone** button is
quicker, but it only tests the link from the PC to the phone, not MT5 itself.

## The PC app's source (`pc/`)

- `Program.cs` (starting, installing, updating), `TrayApp.cs` (bell icon and window), `Installer.cs`
  (start at log-in, shortcuts), `Bridge.cs` (finding and sending alerts), `AlertWindows.cs` (reading MT5's
  Alert window). It's C#, compiled by the compiler that comes with Windows, so nothing needs installing.
- `build.ps1` builds `MT5PcAlarm.exe`. GitHub runs it after writing the private link into `BakedLink.cs`.
- `install.ps1` builds from this folder and installs. A copy built this way has no built-in link and uses
  `%USERPROFILE%\MT5PcAlarm\link.txt`. That file holds the same link name and key as the GitHub secrets
  `LINK_TOPIC` and `LINK_KEY`. If you ever make a new link, update those secrets, then install the newly
  built apps on the phone and the PC.
- The log is `%USERPROFILE%\MT5PcAlarm\bridge.log`; **Open the log** in the window shows it.
