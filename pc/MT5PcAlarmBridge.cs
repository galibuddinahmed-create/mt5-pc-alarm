// MT5 PC Alarm bridge (the Windows side of the MT5 PC Alarm phone app).
//
// Catches every Alert(...) an indicator, EA or script shows in any MetaTrader 5 terminal on this PC, and
// sends it, encrypted, to the phone app through the free ntfy.sh relay, which the app stays connected to.
//
// Two sources:
// - Instantly, from MT5's "Alert" window (AlertWindows.cs), checked 4 times a second: the number of
//   rows says how many alerts just fired, the text box gives the newest message.
// - From each terminal's Experts log ("Alert: ..." lines). MT5 writes it to disk 25-40 seconds late, so
//   it's the backup: an alert already sent from the window is skipped; one that fired together with
//   others (whose text the window doesn't show) is sent "silent" so the phone lists it without ringing
//   again; anything else (the window was missed) is sent normally.
//
// Every 15 minutes it also
// sends a check-in, so the phone can show that the PC is on and which MT5s are open. It checks in at
// once when an MT5 opens or closes, and says goodbye when the PC goes to sleep, shuts down or logs off.
//
// install.ps1 compiles this with the C# compiler that comes with Windows (.NET Framework 4, C# 5 –
// no string interpolation or ?.) and starts it at log-on from Task Scheduler. No window; it writes
// bridge.log next to itself. link.txt (next to it, private) holds the relay topic and the encryption
// key; the phone app is built with the same two values (GitHub secrets LINK_TOPIC and LINK_KEY).
//
//   MT5PcAlarmBridge.exe              run (only one copy runs at a time)
//   MT5PcAlarmBridge.exe --test       send a test alarm to the phone, then exit (exit code 0 = sent)
//   MT5PcAlarmBridge.exe --vector F   write an encryption test vector (fixed test key) to file F

using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Reflection;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using Microsoft.Win32;

static class Bridge
{
    const string Version = "1.2";
    const string Relay = "https://ntfy.sh/";
    // Alert windows are checked every tick, the log files every LogEveryTicks ticks.
    const int PollMs = 250;
    const int LogEveryTicks = 4;
    // Alerts within this time of each other go out as one message (one ring): short for the instant
    // window alerts, longer for log lines (MT5 writes those in bursts anyway).
    const int InstantBatchMs = 500;
    const int BatchWaitMs = 2000;
    // How long an alert sent from the window waits for its (late) log line before it's forgotten.
    static readonly TimeSpan MatchLogWithin = TimeSpan.FromMinutes(10);
    const int MaxAlertsPerMessage = 5;
    const int MaxTextLength = 300;
    // The relay refuses bodies over 4096 bytes; the encrypted, base64 form is about 4/3 of this.
    const int MaxPlainBytes = 2800;
    static readonly TimeSpan HeartbeatEvery = TimeSpan.FromMinutes(15);
    static readonly TimeSpan RescanEvery = TimeSpan.FromMinutes(1);
    // After a restart, carry on where the last run stopped if that was this recent; otherwise start
    // at the end of the logs, so old alerts don't ring.
    static readonly TimeSpan ResumeWithin = TimeSpan.FromMinutes(15);
    // The relay keeps messages for 12 hours; older unsent ones are pointless.
    static readonly TimeSpan DropAfter = TimeSpan.FromHours(12);

    static string dir, logFile, stateFile, linkFile;
    static string topic;
    static byte[] encKey, macKey;
    // Set when Windows wakes from sleep: check in straight away.
    static volatile bool resumed;
    // The terminals being watched, for the goodbye message (sent from Windows' event thread).
    static volatile List<Watcher> watcherSnapshot = new List<Watcher>();

    static int Main(string[] args)
    {
        dir = Path.GetDirectoryName(Assembly.GetExecutingAssembly().Location);
        logFile = Path.Combine(dir, "bridge.log");
        stateFile = Path.Combine(dir, "state.txt");
        linkFile = Path.Combine(dir, "link.txt");
        ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;

        if (args.Length >= 2 && args[0] == "--vector") return WriteVector(args[1]);
        if (!LoadLink())
        {
            Log("Can't start: " + linkFile + " is missing or incomplete. Run install.ps1 again.");
            return 2;
        }
        if (args.Length >= 1 && args[0] == "--test") return SendTest() ? 0 : 1;

        bool first;
        using (var mutex = new Mutex(true, "Local\\MT5PcAlarmBridge", out first))
        {
            if (!first) return 0; // already running
            try
            {
                Run();
            }
            catch (Exception e)
            {
                Log("Stopped by an error: " + e);
                return 3;
            }
        }
        return 0;
    }

    // ---- Main loop ------------------------------------------------------------------------------

    class Outgoing
    {
        public string Kind; // "alerts" or "heartbeat"
        public string Json;
        public DateTime Created;
        public int Count;
        public string Summary;
    }

    static void Run()
    {
        Log("Started, version " + Version);
        var saved = LoadState();
        var watchers = new Dictionary<string, Watcher>(StringComparer.OrdinalIgnoreCase);
        var pending = new List<AlertItem>();
        DateTime firstPending = DateTime.MinValue;
        var queue = new List<Outgoing>();
        DateTime nextRescan = DateTime.MinValue;
        DateTime nextHeartbeat = DateTime.MinValue;
        DateTime nextSend = DateTime.MinValue;
        bool started = true;
        int failures = 0;
        string lastOpen = null;
        bool urgent = false;
        long tick = 0;
        WatchPower();

        while (true)
        {
            DateTime now = DateTime.UtcNow;
            tick++;
            if (now >= nextRescan)
            {
                Rescan(watchers, saved);
                watcherSnapshot = watchers.Values.ToList();
                nextRescan = now + RescanEvery;
                // An MT5 opened or closed: tell the phone now rather than at the next check-in.
                string open = string.Join("|", OpenNames(watchers.Values));
                if (lastOpen != null && open != lastOpen) nextHeartbeat = now;
                lastOpen = open;
            }
            if (resumed)
            {
                resumed = false;
                Log("Windows woke up.");
                nextHeartbeat = now;
                nextSend = now;
                failures = 0;
            }

            // Instant: MT5's Alert windows.
            try
            {
                List<AlertItem> instant = ScanAlertWindows(watchers.Values);
                if (instant.Count > 0)
                {
                    pending.AddRange(instant);
                    urgent = true;
                }
            }
            catch (Exception e)
            {
                ReportWindowError(e);
            }

            // Backup: the log files.
            if (tick % LogEveryTicks == 0)
            {
                bool moved = false;
                var fromLogs = new List<AlertItem>();
                foreach (var w in watchers.Values)
                {
                    try
                    {
                        fromLogs.AddRange(w.Poll());
                    }
                    catch (Exception e)
                    {
                        w.ReportError(e);
                    }
                    if (w.Moved) moved = true;
                    w.Moved = false;
                }
                if (moved) SaveState(watchers.Values);
                pending.AddRange(SkipAlreadySent(fromLogs, now));
            }

            if (pending.Count > 0)
            {
                if (firstPending == DateTime.MinValue) firstPending = now;
                if ((now - firstPending).TotalMilliseconds >= (urgent ? InstantBatchMs : BatchWaitMs))
                {
                    queue.AddRange(AlertMessages(pending));
                    pending.Clear();
                    firstPending = DateTime.MinValue;
                    urgent = false;
                }
            }

            if (now >= nextHeartbeat)
            {
                queue.RemoveAll(o => o.Kind == "heartbeat"); // only the newest check-in matters
                queue.Add(Heartbeat(watchers.Values, started, "on"));
                started = false;
                nextHeartbeat = now + HeartbeatEvery;
            }

            int dropped = queue.RemoveAll(o => now - o.Created > DropAfter);
            if (dropped > 0) Log("Dropped " + dropped + " message(s) that couldn't be sent for 12 hours.");

            while (queue.Count > 0 && DateTime.UtcNow >= nextSend)
            {
                var next = queue[0];
                string error;
                int status;
                if (Post(Seal(next.Json), out error, out status))
                {
                    queue.RemoveAt(0);
                    if (failures > 0) Log("Relay reachable again.");
                    failures = 0;
                    if (next.Kind == "alerts") Log("Sent " + next.Count + " alert(s): " + next.Summary);
                    continue;
                }
                if (status >= 400 && status < 500 && status != 429 && status != 408)
                {
                    // The relay will never take this one (e.g. too big); don't let it block the rest.
                    queue.RemoveAt(0);
                    Log("Relay refused a message (" + error + "); skipped it.");
                    continue;
                }
                failures++;
                if (failures == 1 || failures % 30 == 0)
                {
                    Log("Can't reach the relay (" + error + "); " + queue.Count + " message(s) waiting. Retrying.");
                }
                int waitSeconds = status == 429 ? 60 : failures == 1 ? 5 : failures == 2 ? 10 : failures == 3 ? 30 : 60;
                nextSend = DateTime.UtcNow.AddSeconds(waitSeconds);
                break;
            }

            Thread.Sleep(PollMs);
        }
    }

    // ---- Instant alerts from MT5's Alert windows -------------------------------------------------

    class WindowState
    {
        public int Rows;
        public string Text;
    }

    /// <summary>An alert sent from a window, waiting for its log line (Text null = text unknown).</summary>
    class SentFromWindow
    {
        public string Terminal;
        public string Text;
        public DateTime At;
    }

    static readonly Dictionary<IntPtr, WindowState> windowStates = new Dictionary<IntPtr, WindowState>();
    static readonly List<SentFromWindow> sentFromWindow = new List<SentFromWindow>();
    static bool firstWindowScan = true;
    static Dictionary<uint, string> terminalPids = new Dictionary<uint, string>();
    static DateTime nextPidScan = DateTime.MinValue;
    static string lastWindowError;

    static List<AlertItem> ScanAlertWindows(IEnumerable<Watcher> watchers)
    {
        var found = new List<AlertItem>();
        DateTime now = DateTime.UtcNow;
        if (now >= nextPidScan)
        {
            terminalPids = FindTerminalPids(watchers);
            nextPidScan = now.AddSeconds(2);
        }
        if (terminalPids.Count == 0)
        {
            firstWindowScan = false;
            return found;
        }

        foreach (AlertWindow w in AlertWindows.Find(terminalPids.Keys))
        {
            int rows = AlertWindows.RowCount(w.List);
            if (rows < 0) continue; // MT5 busy: look again next tick
            string text = (AlertWindows.TextOf(w.Edit) ?? "").Trim();
            WindowState before;
            if (!windowStates.TryGetValue(w.Window, out before))
            {
                // Open before the bridge started: those alerts are old. A window that appears later is all new.
                before = firstWindowScan ? new WindowState { Rows = rows, Text = text } : new WindowState { Rows = 0, Text = null };
            }
            windowStates[w.Window] = new WindowState { Rows = rows, Text = text };

            int added;
            if (rows > before.Rows) added = rows - before.Rows;
            else if (rows < before.Rows) added = rows; // the list was emptied, then refilled
            else added = text != before.Text && text.Length > 0 ? 1 : 0; // a full list scrolls: only the text changes
            if (added <= 0) continue;

            string terminal;
            if (!terminalPids.TryGetValue(w.Pid, out terminal)) terminal = "MT5";
            found.Add(new AlertItem
            {
                Time = now,
                Terminal = terminal,
                Source = "",
                Text = text.Length > 0 ? text : "New MT5 alert – details follow",
                More = added - 1,
                Instant = true,
            });
            sentFromWindow.Add(new SentFromWindow { Terminal = terminal, Text = text.Length > 0 ? text : null, At = now });
            for (int i = 1; i < added; i++) sentFromWindow.Add(new SentFromWindow { Terminal = terminal, Text = null, At = now });
        }
        firstWindowScan = false;

        foreach (IntPtr gone in windowStates.Keys.Where(h => !AlertWindows.Exists(h)).ToList()) windowStates.Remove(gone);
        lastWindowError = null;
        return found;
    }

    /// <summary>
    /// Log lines for alerts the window already sent are dropped. A line whose text the window didn't show
    /// (it fired together with others) goes out silent: the phone already rang for it.
    /// </summary>
    static List<AlertItem> SkipAlreadySent(List<AlertItem> fromLogs, DateTime now)
    {
        sentFromWindow.RemoveAll(s => now - s.At > MatchLogWithin);
        var send = new List<AlertItem>();
        foreach (AlertItem a in fromLogs)
        {
            SentFromWindow same = sentFromWindow.FirstOrDefault(s => s.Terminal == a.Terminal && s.Text != null && SameText(s.Text, a.Text));
            if (same != null)
            {
                sentFromWindow.Remove(same);
                continue;
            }
            SentFromWindow unknown = sentFromWindow.FirstOrDefault(s => s.Terminal == a.Terminal && s.Text == null);
            if (unknown != null)
            {
                sentFromWindow.Remove(unknown);
                a.Silent = true;
                a.Time = unknown.At; // when the window showed it
            }
            send.Add(a);
        }
        return send;
    }

    static bool SameText(string fromWindow, string fromLog)
    {
        string w = string.Join(" ", fromWindow.Split((char[])null, StringSplitOptions.RemoveEmptyEntries));
        string l = string.Join(" ", fromLog.Split((char[])null, StringSplitOptions.RemoveEmptyEntries));
        if (w == l) return true;
        // In case one side cuts a very long message short.
        return w.Length >= 40 && l.Length >= 40 && (l.StartsWith(w, StringComparison.Ordinal) || w.StartsWith(l, StringComparison.Ordinal));
    }

    /// <summary>Running MT5s (terminal64.exe), each with the name the phone knows it by.</summary>
    static Dictionary<uint, string> FindTerminalPids(IEnumerable<Watcher> watchers)
    {
        var pids = new Dictionary<uint, string>();
        foreach (var p in Process.GetProcessesByName("terminal64"))
        {
            try
            {
                string dir = Path.GetDirectoryName(p.MainModule.FileName).TrimEnd('\\');
                Watcher w = watchers.FirstOrDefault(x => string.Equals(x.InstallDir.TrimEnd('\\'), dir, StringComparison.OrdinalIgnoreCase));
                pids[(uint)p.Id] = w != null ? w.Name : TerminalName(dir, "000000");
            }
            catch (Exception)
            {
                pids[(uint)p.Id] = "MT5";
            }
            finally
            {
                p.Dispose();
            }
        }
        return pids;
    }

    static void ReportWindowError(Exception e)
    {
        string message = e.GetType().Name + ": " + e.Message;
        if (message == lastWindowError) return;
        lastWindowError = message;
        Log("Can't check MT5's Alert windows (" + message + "); alerts still come from the logs, later.");
    }

    static void Rescan(Dictionary<string, Watcher> watchers, Dictionary<string, SavedPosition> saved)
    {
        string root = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "MetaQuotes", "Terminal");
        if (!Directory.Exists(root)) return;
        foreach (string dataDir in Directory.GetDirectories(root))
        {
            string id = Path.GetFileName(dataDir);
            if (watchers.ContainsKey(id)) continue;
            string origin = Path.Combine(dataDir, "origin.txt");
            if (!File.Exists(origin) || !Directory.Exists(Path.Combine(dataDir, "MQL5"))) continue; // not an MT5
            string installDir;
            try
            {
                installDir = File.ReadAllText(origin).Trim();
            }
            catch (Exception)
            {
                continue;
            }
            string name = TerminalName(installDir, id);
            if (watchers.Values.Any(w => w.Name == name)) name = name + " (" + id.Substring(0, 4) + ")";
            SavedPosition position;
            saved.TryGetValue(id, out position);
            var watcher = new Watcher(id, name, installDir, Path.Combine(dataDir, "MQL5", "Logs"), position);
            watchers[id] = watcher;
            Log("Watching " + name + " (" + id + ")" + (watcher.Resumed ? ", carrying on where the last run stopped" : ""));
        }
    }

    /// <summary>"C:\Program Files\Fusion Markets MetaTrader 5" → "Fusion Markets".</summary>
    static string TerminalName(string installDir, string id)
    {
        string name = Path.GetFileName(installDir.TrimEnd('\\', '/'));
        foreach (string noise in new[] { "MetaTrader 5", "MetaTrader5", "MT5 Terminal", "Terminal", "MT5" })
        {
            int at = name.IndexOf(noise, StringComparison.OrdinalIgnoreCase);
            if (at >= 0) name = name.Remove(at, noise.Length);
        }
        name = string.Join(" ", name.Split(new[] { ' ' }, StringSplitOptions.RemoveEmptyEntries));
        return name.Length > 0 ? name : "MT5 " + id.Substring(0, 6);
    }

    static List<string> OpenNames(IEnumerable<Watcher> watchers)
    {
        HashSet<string> open = OpenInstallDirs();
        return watchers.Where(w => open.Contains(w.InstallDir.TrimEnd('\\'))).Select(w => w.Name).OrderBy(n => n).ToList();
    }

    /// <summary>
    /// Tells the phone straight away when the PC goes to sleep, shuts down or logs off, so it can show that
    /// instead of waiting for missed check-ins. Windows only allows a moment for this, so it's best effort.
    /// </summary>
    static void WatchPower()
    {
        try
        {
            SystemEvents.PowerModeChanged += (sender, e) =>
            {
                if (e.Mode == PowerModes.Suspend) SayGoodbye("sleep");
                else if (e.Mode == PowerModes.Resume) resumed = true;
            };
            SystemEvents.SessionEnding += (sender, e) =>
                SayGoodbye(e.Reason == SessionEndReasons.Logoff ? "logoff" : "shutdown");
        }
        catch (Exception e)
        {
            Log("Can't watch for sleep/shutdown (" + e.Message + "); the phone notices from missed check-ins instead.");
        }
    }

    static void SayGoodbye(string state)
    {
        try
        {
            Outgoing goodbye = Heartbeat(watcherSnapshot, false, state);
            string error;
            int status;
            bool ok = Post(Seal(goodbye.Json), out error, out status, 3000);
            Log(ok ? "Told the phone: " + state + "." : "Couldn't tell the phone about " + state + ": " + error);
        }
        catch (Exception e)
        {
            Log("Goodbye failed: " + e.Message);
        }
    }

    static HashSet<string> OpenInstallDirs()
    {
        var open = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        foreach (var p in Process.GetProcessesByName("terminal64"))
        {
            try
            {
                open.Add(Path.GetDirectoryName(p.MainModule.FileName).TrimEnd('\\'));
            }
            catch (Exception)
            {
                // Can't see this one's path; leave it out.
            }
            finally
            {
                p.Dispose();
            }
        }
        return open;
    }

    // ---- Messages -------------------------------------------------------------------------------

    static List<Outgoing> AlertMessages(List<AlertItem> alerts)
    {
        var messages = new List<Outgoing>();
        for (int start = 0; start < alerts.Count; start += MaxAlertsPerMessage)
        {
            var chunk = alerts.Skip(start).Take(MaxAlertsPerMessage).ToList();
            int limit = MaxTextLength;
            string json;
            while (true)
            {
                var items = chunk.Select(a => AlertJson(a, limit));
                json = "{\"v\":1,\"type\":\"alerts\",\"sent\":" + Ms(DateTime.UtcNow) + ",\"alerts\":[" + string.Join(",", items) + "]}";
                if (Encoding.UTF8.GetByteCount(json) <= MaxPlainBytes || limit <= 60) break;
                limit = limit * 2 / 3;
            }
            messages.Add(new Outgoing
            {
                Kind = "alerts",
                Json = json,
                Created = DateTime.UtcNow,
                Count = chunk.Count,
                Summary = (chunk.Any(a => a.Instant) ? "instant" : chunk.All(a => a.Silent) ? "details from log, no ring" : "from log") +
                    (chunk.Sum(a => a.More) > 0 ? " (+" + chunk.Sum(a => a.More) + " more)" : "") + ": " +
                    Shorten(chunk[0].Terminal + " - " + chunk[0].Text, 120),
            });
        }
        return messages;
    }

    static string AlertJson(AlertItem a, int limit)
    {
        return "{\"time\":" + Ms(a.Time) +
            ",\"terminal\":" + Str(a.Terminal) +
            ",\"source\":" + Str(Shorten(a.Source, 80)) +
            ",\"text\":" + Str(Shorten(a.Text, limit)) +
            (a.More > 0 ? ",\"more\":" + a.More : "") +
            (a.Silent ? ",\"silent\":true" : "") +
            (a.Test ? ",\"test\":true" : "") + "}";
    }

    /// <summary>state: "on", or why the PC is going away: "sleep", "shutdown" or "logoff".</summary>
    static Outgoing Heartbeat(IEnumerable<Watcher> watchers, bool started, string state)
    {
        HashSet<string> open = OpenInstallDirs();
        var terminals = watchers.OrderBy(w => w.Name).Select(w =>
            "{\"name\":" + Str(w.Name) + ",\"open\":" + (open.Contains(w.InstallDir.TrimEnd('\\')) ? "true" : "false") + "}");
        string json = "{\"v\":1,\"type\":\"heartbeat\",\"sent\":" + Ms(DateTime.UtcNow) +
            ",\"bridge\":" + Str(Version) + ",\"started\":" + (started ? "true" : "false") +
            ",\"state\":" + Str(state) + ",\"terminals\":[" + string.Join(",", terminals) + "]}";
        return new Outgoing { Kind = "heartbeat", Json = json, Created = DateTime.UtcNow, Count = 0, Summary = "" };
    }

    static bool SendTest()
    {
        var test = new AlertItem
        {
            Time = DateTime.UtcNow,
            Terminal = "Your PC",
            Source = "MT5 PC Alarm",
            Text = "Test alarm from your PC. If your phone rang, the link works.",
            Test = true,
        };
        string json = "{\"v\":1,\"type\":\"alerts\",\"sent\":" + Ms(DateTime.UtcNow) + ",\"alerts\":[" + AlertJson(test, MaxTextLength) + "]}";
        string error;
        int status;
        bool ok = Post(Seal(json), out error, out status);
        Log(ok ? "Test alarm sent." : "Test alarm NOT sent: " + error);
        return ok;
    }

    static bool Post(string body, out string error, out int status)
    {
        return Post(body, out error, out status, 15000);
    }

    static bool Post(string body, out string error, out int status, int timeoutMs)
    {
        error = null;
        status = 0;
        try
        {
            var request = (HttpWebRequest)WebRequest.Create(Relay + topic);
            request.Method = "POST";
            request.Timeout = timeoutMs;
            request.ReadWriteTimeout = timeoutMs;
            request.ContentType = "text/plain";
            request.UserAgent = "MT5PcAlarmBridge/" + Version;
            request.Headers["Firebase"] = "no"; // only our app listens; don't forward it anywhere else
            byte[] data = Encoding.ASCII.GetBytes(body);
            request.ContentLength = data.Length;
            using (Stream s = request.GetRequestStream()) s.Write(data, 0, data.Length);
            using (var response = (HttpWebResponse)request.GetResponse()) status = (int)response.StatusCode;
            return true;
        }
        catch (WebException e)
        {
            var response = e.Response as HttpWebResponse;
            if (response != null)
            {
                status = (int)response.StatusCode;
                error = "HTTP " + status;
                response.Close();
            }
            else
            {
                error = e.Status.ToString();
            }
            return false;
        }
        catch (Exception e)
        {
            error = e.GetType().Name + ": " + e.Message;
            return false;
        }
    }

    // ---- Encryption -----------------------------------------------------------------------------
    // "m1." + base64(iv[16] | AES-256-CBC ciphertext | HMAC-SHA256(iv | ciphertext)[32]).
    // Both keys are derived from the shared 32-byte secret, so the relay can neither read nor fake alerts.

    static void DeriveKeys(byte[] secret)
    {
        using (var h = new HMACSHA256(secret))
        {
            encKey = h.ComputeHash(Encoding.ASCII.GetBytes("mt5pcalarm-enc"));
            macKey = h.ComputeHash(Encoding.ASCII.GetBytes("mt5pcalarm-mac"));
        }
    }

    static string Seal(string json)
    {
        byte[] plain = Encoding.UTF8.GetBytes(json);
        byte[] iv = new byte[16];
        using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(iv);
        byte[] cipher;
        using (Aes aes = Aes.Create())
        {
            aes.KeySize = 256;
            aes.Mode = CipherMode.CBC;
            aes.Padding = PaddingMode.PKCS7;
            aes.Key = encKey;
            aes.IV = iv;
            using (ICryptoTransform encryptor = aes.CreateEncryptor()) cipher = encryptor.TransformFinalBlock(plain, 0, plain.Length);
        }
        byte[] body = new byte[16 + cipher.Length + 32];
        Buffer.BlockCopy(iv, 0, body, 0, 16);
        Buffer.BlockCopy(cipher, 0, body, 16, cipher.Length);
        byte[] mac;
        using (var h = new HMACSHA256(macKey)) mac = h.ComputeHash(body, 0, 16 + cipher.Length);
        Buffer.BlockCopy(mac, 0, body, 16 + cipher.Length, 32);
        return "m1." + Convert.ToBase64String(body);
    }

    static int WriteVector(string path)
    {
        byte[] secret = new byte[32];
        for (int i = 0; i < 32; i++) secret[i] = (byte)i;
        DeriveKeys(secret);
        string plain = "{\"v\":1,\"type\":\"alerts\",\"sent\":1795000000000,\"alerts\":[{\"time\":1795000000000," +
            "\"terminal\":\"Fusion Markets\",\"source\":\"SmaEngulfScanner (CADJPY,H1)\",\"text\":\"SMA engulf: M5 CADJPY SELL | stoch 96 ✓\"}]}";
        File.WriteAllText(path,
            "secret=" + Convert.ToBase64String(secret) + "\n" +
            "plain=" + plain + "\n" +
            "sealed=" + Seal(plain) + "\n", new UTF8Encoding(false));
        return 0;
    }

    static bool LoadLink()
    {
        if (!File.Exists(linkFile)) return false;
        string key = null;
        foreach (string raw in File.ReadAllLines(linkFile))
        {
            string line = raw.Trim();
            if (line.StartsWith("topic=")) topic = line.Substring(6).Trim();
            else if (line.StartsWith("key=")) key = line.Substring(4).Trim();
        }
        if (string.IsNullOrEmpty(topic) || string.IsNullOrEmpty(key)) return false;
        byte[] secret;
        try
        {
            secret = Convert.FromBase64String(key);
        }
        catch (FormatException)
        {
            return false;
        }
        if (secret.Length != 32) return false;
        DeriveKeys(secret);
        return true;
    }

    // ---- Remembering where each log was read up to ----------------------------------------------

    static Dictionary<string, SavedPosition> LoadState()
    {
        var saved = new Dictionary<string, SavedPosition>(StringComparer.OrdinalIgnoreCase);
        try
        {
            if (!File.Exists(stateFile)) return saved;
            foreach (string line in File.ReadAllLines(stateFile))
            {
                string[] p = line.Split('|');
                if (p.Length != 4) continue;
                var s = new SavedPosition
                {
                    File = p[1],
                    Offset = long.Parse(p[2], CultureInfo.InvariantCulture),
                    SavedAt = new DateTime(long.Parse(p[3], CultureInfo.InvariantCulture), DateTimeKind.Utc),
                };
                if (DateTime.UtcNow - s.SavedAt <= ResumeWithin) saved[p[0]] = s;
            }
        }
        catch (Exception e)
        {
            Log("Couldn't read state.txt (" + e.Message + "); starting at the end of the logs.");
        }
        return saved;
    }

    static void SaveState(IEnumerable<Watcher> watchers)
    {
        try
        {
            string ticks = DateTime.UtcNow.Ticks.ToString(CultureInfo.InvariantCulture);
            var lines = watchers.Where(w => w.CurrentFile != null).Select(w =>
                w.Id + "|" + w.CurrentFile + "|" + w.SafeOffset.ToString(CultureInfo.InvariantCulture) + "|" + ticks);
            string temp = stateFile + ".tmp";
            File.WriteAllLines(temp, lines.ToArray());
            if (File.Exists(stateFile)) File.Delete(stateFile);
            File.Move(temp, stateFile);
        }
        catch (Exception)
        {
            // Only matters after a restart.
        }
    }

    // ---- Helpers --------------------------------------------------------------------------------

    static readonly object logLock = new object();

    public static void Log(string message)
    {
        lock (logLock)
        {
            try
            {
                var info = new FileInfo(logFile);
                if (info.Exists && info.Length > 512 * 1024)
                {
                    string[] lines = File.ReadAllLines(logFile);
                    File.WriteAllLines(logFile, lines.Skip(lines.Length / 2).ToArray());
                }
                File.AppendAllText(logFile, DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss", CultureInfo.InvariantCulture) + "  " + message + Environment.NewLine);
            }
            catch (Exception)
            {
                // Logging must never stop the bridge.
            }
        }
    }

    static long Ms(DateTime utc)
    {
        return (long)(utc - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalMilliseconds;
    }

    static string Shorten(string s, int max)
    {
        if (s == null) return "";
        return s.Length <= max ? s : s.Substring(0, max - 1) + "…";
    }

    static string Str(string s)
    {
        var b = new StringBuilder("\"");
        foreach (char c in s ?? "")
        {
            switch (c)
            {
                case '"': b.Append("\\\""); break;
                case '\\': b.Append("\\\\"); break;
                case '\n': b.Append("\\n"); break;
                case '\r': b.Append("\\r"); break;
                case '\t': b.Append("\\t"); break;
                default:
                    if (c < 0x20) b.Append("\\u").Append(((int)c).ToString("x4"));
                    else b.Append(c);
                    break;
            }
        }
        return b.Append('"').ToString();
    }
}

class SavedPosition
{
    public string File;
    public long Offset;
    public DateTime SavedAt;
}

class AlertItem
{
    public DateTime Time;
    public string Terminal;
    public string Source;
    public string Text;
    public bool Test;
    /// <summary>From the Alert window: further alerts that fired at the same moment (their text comes from the log).</summary>
    public int More;
    /// <summary>From the log, for an alert the phone already rang for: list it, don't ring again.</summary>
    public bool Silent;
    public bool Instant;
}

/// <summary>
/// Follows one terminal's Experts log (MQL5\Logs\yyyymmdd.log, UTF-16) as MT5 writes it, moving on to
/// the next day's file when it appears. Lines look like
/// "IK\t0\t12:10:02.163\tSmaEngulfScanner (CADJPY,H1)\tAlert: SMA engulf: M5 CADJPY SELL | ...".
/// </summary>
class Watcher
{
    public readonly string Id, Name, InstallDir, LogsDir;
    public string CurrentFile; // file name only
    public bool Moved;
    public bool Resumed;

    long offset;
    int pendingByte = -1;  // half of a UTF-16 character read so far
    string partialLine = "";
    string lastError;

    public Watcher(string id, string name, string installDir, string logsDir, SavedPosition saved)
    {
        Id = id;
        Name = name;
        InstallDir = installDir;
        LogsDir = logsDir;
        CurrentFile = NewestLog();
        if (CurrentFile == null) return; // no log yet: read the first one from the start when it appears
        long length = Length(CurrentFile);
        if (saved != null && string.Equals(saved.File, CurrentFile, StringComparison.OrdinalIgnoreCase) &&
            saved.Offset <= length && saved.Offset % 2 == 0)
        {
            offset = saved.Offset;
            Resumed = true;
        }
        else
        {
            offset = length - length % 2; // start at the end: only alerts from now on
        }
    }

    /// <summary>Where the last complete line ends – safe to carry on from after a restart.</summary>
    public long SafeOffset
    {
        get { return offset - (pendingByte >= 0 ? 1 : 0) - partialLine.Length * 2L; }
    }

    public List<AlertItem> Poll()
    {
        var found = new List<AlertItem>();
        string newest = NewestLog();
        if (newest == null) return found;
        if (CurrentFile == null)
        {
            CurrentFile = newest;
            offset = 0;
            Moved = true;
        }
        if (!string.Equals(newest, CurrentFile, StringComparison.OrdinalIgnoreCase))
        {
            try
            {
                ReadNew(found); // the rest of the previous day's file
            }
            catch (IOException)
            {
                // MT5 deletes old logs when it starts; then there's nothing more to read in it.
            }
            CurrentFile = newest;
            offset = 0;
            pendingByte = -1;
            partialLine = "";
            Moved = true;
        }
        ReadNew(found);
        lastError = null;
        return found;
    }

    public void ReportError(Exception e)
    {
        // Log a problem once, not every second.
        string message = e.GetType().Name + ": " + e.Message;
        if (message == lastError) return;
        lastError = message;
        Bridge.Log("Can't read " + Name + "'s log: " + message);
    }

    string NewestLog()
    {
        if (!Directory.Exists(LogsDir)) return null;
        string newest = null;
        foreach (string path in Directory.GetFiles(LogsDir, "*.log"))
        {
            string file = Path.GetFileName(path);
            if (file.Length != 12 || !file.Substring(0, 8).All(char.IsDigit)) continue;
            if (newest == null || string.CompareOrdinal(file, newest) > 0) newest = file;
        }
        return newest;
    }

    long Length(string file)
    {
        using (var fs = Open(file)) return fs.Length;
    }

    FileStream Open(string file)
    {
        // MT5 keeps the file open for writing; share everything so neither side gets in the other's way.
        return new FileStream(Path.Combine(LogsDir, file), FileMode.Open, FileAccess.Read,
            FileShare.ReadWrite | FileShare.Delete);
    }

    void ReadNew(List<AlertItem> found)
    {
        byte[] buffer;
        int read;
        using (FileStream fs = Open(CurrentFile))
        {
            long length = fs.Length;
            if (length < offset)
            {
                // The file was replaced or emptied: start it again.
                offset = 0;
                pendingByte = -1;
                partialLine = "";
            }
            if (length == offset) return;
            fs.Seek(offset, SeekOrigin.Begin);
            buffer = new byte[(int)Math.Min(length - offset, 4 * 1024 * 1024)];
            read = 0;
            while (read < buffer.Length)
            {
                int n = fs.Read(buffer, read, buffer.Length - read);
                if (n <= 0) break;
                read += n;
            }
        }
        if (read == 0) return;
        offset += read;
        Moved = true;

        // Join with half a character left over from last time, and keep any new odd byte for next time.
        byte[] bytes;
        if (pendingByte >= 0)
        {
            bytes = new byte[read + 1];
            bytes[0] = (byte)pendingByte;
            Buffer.BlockCopy(buffer, 0, bytes, 1, read);
        }
        else
        {
            bytes = buffer;
        }
        int total = pendingByte >= 0 ? read + 1 : read;
        int even = total - total % 2;
        pendingByte = total % 2 == 1 ? bytes[total - 1] : -1;

        string text = partialLine + Encoding.Unicode.GetString(bytes, 0, even);
        int lineStart = 0;
        while (true)
        {
            int newline = text.IndexOf('\n', lineStart);
            if (newline < 0) break;
            HandleLine(text.Substring(lineStart, newline - lineStart), found);
            lineStart = newline + 1;
        }
        partialLine = text.Substring(lineStart);
    }

    void HandleLine(string line, List<AlertItem> found)
    {
        line = line.TrimEnd('\r').TrimStart('\uFEFF');
        string[] parts = line.Split('\t');
        if (parts.Length < 5) return;
        string message = string.Join("\t", parts, 4, parts.Length - 4);
        if (!message.StartsWith("Alert: ", StringComparison.Ordinal)) return;
        found.Add(new AlertItem
        {
            Time = LoggedAt(parts[2]),
            Terminal = Name,
            Source = parts[3].Trim(),
            Text = message.Substring(7).Trim(),
        });
    }

    /// <summary>When MT5 logged the line: the log file's date (yyyymmdd.log) and the line's "HH:mm:ss.fff", PC time.</summary>
    DateTime LoggedAt(string clock)
    {
        DateTime now = DateTime.UtcNow;
        DateTime local;
        if (CurrentFile == null || !DateTime.TryParseExact(CurrentFile.Substring(0, 8) + " " + clock.Trim(), "yyyyMMdd HH:mm:ss.fff",
                CultureInfo.InvariantCulture, DateTimeStyles.AssumeLocal, out local))
        {
            return now;
        }
        DateTime utc = local.ToUniversalTime();
        return utc > now ? now : utc;
    }
}
