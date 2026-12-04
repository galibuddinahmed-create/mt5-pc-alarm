// The visible part of MT5 PC Alarm for Windows: the bell icon by the clock (green = sending alerts,
// amber = needs a look, red = alerts can't reach the phone), its menu, and the status window.

using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.Drawing.Text;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;

/// <summary>What the icon and window say, worked out from the bridge's status.</summary>
class Verdict
{
    public const int Ok = 0, Warn = 1, Bad = 2;
    public int Level;
    public string Title;
    public string Detail;
    public string Tooltip;

    public static Verdict Of(Bridge.Status s, bool linked)
    {
        DateTime now = DateTime.UtcNow;
        var open = s.Terminals.Where(t => t.Open).Select(t => t.Name).ToList();
        if (!linked)
        {
            return Make(Bad, "Not linked to your phone",
                "This copy has no link to your phone app, so it can't send alerts. Download MT5-PC-Alarm-Windows.exe " +
                "from your GitHub Releases page and run it.", "not linked to your phone");
        }
        bool wifi = s.WifiPeer != null;
        // Firebase working is enough on its own: it's the backup the phone relies on most.
        bool pushWorks = s.PushConfigured && s.PushOk != false;
        bool pushDown = !s.PushConfigured || s.PushOk == false && now - s.PushFailingSince > TimeSpan.FromMinutes(1);
        if (!wifi && pushDown && s.RelayOk == false && now - s.RelayFailingSince > TimeSpan.FromMinutes(1))
        {
            return Make(Bad, "Can't reach your phone",
                "The relay that passes alerts to your phone can't be reached (" + (s.RelayError ?? "no answer") + "). Check this " +
                "PC's internet. Alerts are kept and sent when it's back, for up to 12 hours.", "no internet?");
        }
        if (s.Terminals.Count == 0)
        {
            return Make(Warn, "No MT5 found on this PC", "Install MetaTrader 5 and open it once. It's picked up within a minute.",
                "no MT5 found");
        }
        if (open.Count == 0)
        {
            return Make(Warn, "No MT5 is open", "Alerts only come from MT5s that are open. Open MetaTrader 5 and it's " +
                "picked up within a minute.", "no MT5 open");
        }
        if (s.WindowProblem != null) return Make(Warn, "Alerts are slower than usual", s.WindowProblem, "alerts slower than usual");
        if (!wifi && !pushWorks && s.RelayOk == false) return Make(Warn, "Reconnecting…", "Trying to reach the relay again (" + s.RelayError + ").", "reconnecting");
        if (!wifi && s.Waiting > 0)
        {
            return Make(Warn, s.Waiting + " alert message(s) waiting to be sent", "They go out as soon as the relay answers.",
                "alerts waiting");
        }
        if (wifi)
        {
            return Make(Ok, "Sending MT5 alerts to your phone",
                "Watching " + string.Join(", ", open) + ". Your phone is linked over the Wi-Fi: an alert reaches it the " +
                "moment it pops up here" + (s.RelayOk == false ? " (the internet backup can't be reached right now)." : "."),
                "OK, Wi-Fi link, " + open.Count + " MT5 open");
        }
        return Make(Ok, "Sending MT5 alerts to your phone",
            "Watching " + string.Join(", ", open) + ". An alert reaches your phone about a second after it pops up here.",
            "OK, " + open.Count + " MT5 open");
    }

    static Verdict Make(int level, string title, string detail, string tip)
    {
        string tooltip = Program.AppName + " – " + tip;
        if (tooltip.Length > 63) tooltip = tooltip.Substring(0, 63);
        return new Verdict { Level = level, Title = title, Detail = detail, Tooltip = tooltip };
    }
}

class TrayApp : ApplicationContext
{
    readonly bool linked;
    readonly NotifyIcon tray;
    readonly Icon[] icons;
    readonly Control invoker;
    readonly System.Windows.Forms.Timer timer;
    readonly ToolStripMenuItem autostartItem;
    readonly EventWaitHandle showEvent, quitEvent;
    StatusForm form;
    int shownLevel = -1;
    bool quitting;

    public TrayApp(bool showWindow, bool linked)
    {
        this.linked = linked;
        invoker = new Control();
        invoker.CreateControl();

        int size = SystemInformation.SmallIconSize.Width;
        icons = new[] { Icons.Tray(size, Icons.Ok), Icons.Tray(size, Icons.Warn), Icons.Tray(size, Icons.Bad) };

        var menu = new ContextMenuStrip();
        var open = new ToolStripMenuItem("Open MT5 PC Alarm", null, (s, e) => ShowWindow());
        open.Font = new Font(open.Font, FontStyle.Bold);
        menu.Items.Add(open);
        menu.Items.Add(new ToolStripMenuItem("Send a test alarm to my phone", null, (s, e) => SendTest()));
        menu.Items.Add(new ToolStripSeparator());
        autostartItem = new ToolStripMenuItem("Start when I log in to Windows", null, (s, e) => SetAutostart(!autostartItem.Checked));
        menu.Items.Add(autostartItem);
        menu.Items.Add(new ToolStripMenuItem("Open the log", null, (s, e) => OpenLog()));
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add(new ToolStripMenuItem("Quit", null, (s, e) => Quit(true)));
        menu.Opening += (s, e) => autostartItem.Checked = Installer.IsAutostartOn();

        tray = new NotifyIcon
        {
            Icon = icons[Verdict.Warn],
            Text = Program.AppName + " – starting…",
            ContextMenuStrip = menu,
            Visible = true,
        };
        tray.MouseClick += (s, e) =>
        {
            if (e.Button == MouseButtons.Left) ShowWindow();
        };
        tray.BalloonTipClicked += (s, e) => ShowWindow();

        // A second start (double-clicking the shortcut) asks this copy to show its window; an update asks it to quit.
        showEvent = new EventWaitHandle(false, EventResetMode.AutoReset, Program.ShowEventName);
        quitEvent = new EventWaitHandle(false, EventResetMode.AutoReset, Program.QuitEventName);
        ThreadPool.RegisterWaitForSingleObject(showEvent, (st, timedOut) => invoker.BeginInvoke((MethodInvoker)ShowWindow), null, -1, false);
        ThreadPool.RegisterWaitForSingleObject(quitEvent, (st, timedOut) => invoker.BeginInvoke((MethodInvoker)(() => Quit(false))), null, -1, true);

        timer = new System.Windows.Forms.Timer { Interval = 1000 };
        timer.Tick += (s, e) => Refresh();
        timer.Start();
        Refresh();
        if (showWindow || !linked) ShowWindow();
    }

    public void ShowWindow()
    {
        if (quitting) return;
        if (form == null || form.IsDisposed)
        {
            form = new StatusForm(SendTest, OpenLog, Installer.IsAutostartOn, SetAutostart);
        }
        Refresh();
        form.Show();
        if (form.WindowState == FormWindowState.Minimized) form.WindowState = FormWindowState.Normal;
        form.Activate();
    }

    void Refresh()
    {
        if (quitting) return;
        Bridge.Status s = Bridge.GetStatus();
        Verdict v = Verdict.Of(s, linked);
        if (v.Level != shownLevel)
        {
            tray.Icon = icons[v.Level];
            shownLevel = v.Level;
        }
        tray.Text = v.Tooltip;
        if (form != null && !form.IsDisposed && form.Visible) form.Render(s, v, linked);
    }

    public void SendTest()
    {
        ThreadPool.QueueUserWorkItem(_ =>
        {
            string error = Bridge.SendTest();
            invoker.BeginInvoke((MethodInvoker)(() =>
            {
                if (error == null)
                {
                    tray.ShowBalloonTip(6000, "Test alarm sent", "Your phone should ring within a few seconds.", ToolTipIcon.Info);
                }
                else
                {
                    tray.ShowBalloonTip(8000, "Test alarm not sent", "Couldn't reach the relay: " + error + ". Check this PC's internet.",
                        ToolTipIcon.Warning);
                }
                Refresh();
            }));
        });
    }

    void SetAutostart(bool on)
    {
        if (!Installer.SetAutostart(on))
        {
            MessageBox.Show("Couldn't change that setting.", Program.AppName, MessageBoxButtons.OK, MessageBoxIcon.Warning);
        }
        autostartItem.Checked = Installer.IsAutostartOn();
    }

    void OpenLog()
    {
        if (File.Exists(Bridge.LogFile)) Process.Start("notepad.exe", "\"" + Bridge.LogFile + "\"");
        else MessageBox.Show("There's no log yet.", Program.AppName);
    }

    void Quit(bool byYou)
    {
        if (quitting) return;
        if (byYou && MessageBox.Show(
                "Quit MT5 PC Alarm?\n\nAlerts from this PC won't reach your phone until you start it again (the MT5 PC Alarm " +
                "icon on the desktop) or log in to Windows again.", Program.AppName,
                MessageBoxButtons.YesNo, MessageBoxIcon.Question) != DialogResult.Yes)
        {
            return;
        }
        quitting = true;
        timer.Stop();
        tray.Visible = false;
        // Tell the phone it was closed on purpose (not for an update: that starts again straight away).
        Bridge.Stop(byYou);
        if (form != null) form.Dispose();
        ExitThread();
    }
}

class StatusForm : Form
{
    readonly Label title, detail, info;
    readonly ListView terminals, recent;
    readonly CheckBox autostart;
    readonly Func<bool> getAutostart;
    readonly Action<bool> setAutostart;
    string terminalsKey, recentKey;
    bool settingAutostart;
    readonly float scale;

    public StatusForm(Action sendTest, Action openLog, Func<bool> getAutostart, Action<bool> setAutostart)
    {
        this.getAutostart = getAutostart;
        this.setAutostart = setAutostart;
        using (Graphics g = CreateGraphics()) scale = g.DpiX / 96f;

        Text = Program.AppName;
        Icon = Icons.Window();
        Font = new Font("Segoe UI", 10f);
        AutoScaleMode = AutoScaleMode.None;
        StartPosition = FormStartPosition.CenterScreen;
        Size = new Size(S(760), S(600));
        MinimumSize = new Size(S(520), S(420));
        BackColor = SystemColors.Window;

        var layout = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            ColumnCount = 1,
            RowCount = 8,
            Padding = new Padding(S(14), S(10), S(14), S(10)),
        };
        layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100f));
        Controls.Add(layout);

        title = new Label { AutoSize = true, Font = new Font("Segoe UI", 15f, FontStyle.Bold), Margin = new Padding(0, 0, 0, S(2)) };
        detail = new Label { AutoSize = true, Margin = new Padding(0, 0, 0, S(10)), MaximumSize = new Size(S(700), 0) };
        terminals = MakeList(new[] { "MT5 on this PC", "Status" }, new[] { 300, 380 });
        recent = MakeList(new[] { "Time", "MT5", "Alert", "How it was sent" }, new[] { 80, 130, 330, 140 });
        info = new Label { AutoSize = true, ForeColor = SystemColors.GrayText, Margin = new Padding(0, S(6), 0, S(6)), MaximumSize = new Size(S(700), 0) };

        var buttons = new FlowLayoutPanel { AutoSize = true, Dock = DockStyle.Fill, WrapContents = true, Margin = new Padding(0) };
        var test = new Button { Text = "Send a test alarm to my phone", AutoSize = true, Padding = new Padding(S(6), S(2), S(6), S(2)) };
        test.Click += (s, e) => sendTest();
        var log = new Button { Text = "Open the log", AutoSize = true, Padding = new Padding(S(6), S(2), S(6), S(2)) };
        log.Click += (s, e) => openLog();
        autostart = new CheckBox { Text = "Start when I log in to Windows", AutoSize = true, Margin = new Padding(S(12), S(7), 0, 0) };
        autostart.CheckedChanged += (s, e) =>
        {
            if (settingAutostart) return;
            this.setAutostart(autostart.Checked);
            ShowAutostart();
        };
        buttons.Controls.Add(test);
        buttons.Controls.Add(log);
        buttons.Controls.Add(autostart);

        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.Controls.Add(title, 0, 0);
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.Controls.Add(detail, 0, 1);
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.Controls.Add(Heading("Your MT5s"), 0, 2);
        layout.RowStyles.Add(new RowStyle(SizeType.Absolute, S(166)));
        layout.Controls.Add(terminals, 0, 3);
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.Controls.Add(Heading("Alerts sent to your phone"), 0, 4);
        layout.RowStyles.Add(new RowStyle(SizeType.Percent, 100f));
        layout.Controls.Add(recent, 0, 5);
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.Controls.Add(info, 0, 6);
        layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        layout.Controls.Add(buttons, 0, 7);

        Shown += (s, e) => ShowAutostart();
        Resize += (s, e) => FitColumns();
    }

    int S(int pixels)
    {
        return (int)Math.Round(pixels * scale);
    }

    Label Heading(string text)
    {
        return new Label { Text = text, AutoSize = true, Font = new Font("Segoe UI", 10.5f, FontStyle.Bold), Margin = new Padding(0, S(4), 0, S(4)) };
    }

    ListView MakeList(string[] columns, int[] widths)
    {
        var list = new ListView
        {
            View = View.Details,
            FullRowSelect = true,
            HeaderStyle = ColumnHeaderStyle.Nonclickable,
            Dock = DockStyle.Fill,
            MultiSelect = false,
            Margin = new Padding(0, 0, 0, S(6)),
        };
        for (int i = 0; i < columns.Length; i++) list.Columns.Add(columns[i], S(widths[i]));
        return list;
    }

    /// <summary>The widest column (the alert text) takes up the space left.</summary>
    void FitColumns()
    {
        Fit(terminals, 1);
        Fit(recent, 2);
    }

    void Fit(ListView list, int stretch)
    {
        int others = 0;
        for (int i = 0; i < list.Columns.Count; i++)
        {
            if (i != stretch) others += list.Columns[i].Width;
        }
        int width = list.ClientSize.Width - others - 2;
        if (width > S(120)) list.Columns[stretch].Width = width;
    }

    void ShowAutostart()
    {
        settingAutostart = true;
        autostart.Checked = getAutostart();
        settingAutostart = false;
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        // Closing the window only hides it; the app keeps running by the clock.
        if (e.CloseReason == CloseReason.UserClosing)
        {
            e.Cancel = true;
            Hide();
        }
        base.OnFormClosing(e);
    }

    public void Render(Bridge.Status s, Verdict v, bool linked)
    {
        title.Text = (v.Level == Verdict.Ok ? "✔  " : v.Level == Verdict.Warn ? "⚠  " : "✖  ") + v.Title;
        title.ForeColor = v.Level == Verdict.Ok ? Icons.Ok : v.Level == Verdict.Warn ? Icons.Warn : Icons.Bad;
        detail.Text = v.Detail;

        string tKey = string.Join("|", s.Terminals.Select(t => t.Name + t.Open));
        if (tKey != terminalsKey)
        {
            terminalsKey = tKey;
            terminals.BeginUpdate();
            terminals.Items.Clear();
            foreach (var t in s.Terminals)
            {
                var item = new ListViewItem(new[] { t.Name, t.Open ? "Open – alerts are sent" : "Closed" });
                if (!t.Open) item.ForeColor = SystemColors.GrayText;
                terminals.Items.Add(item);
            }
            terminals.EndUpdate();
        }

        string rKey = s.Recent.Count + "|" + (s.Recent.Count > 0 ? s.Recent[0].Time.Ticks + s.Recent[0].Text : "");
        if (rKey != recentKey)
        {
            recentKey = rKey;
            recent.BeginUpdate();
            recent.Items.Clear();
            if (s.Recent.Count == 0)
            {
                recent.Items.Add(new ListViewItem(new[] { "", "", "None yet since this app started.", "" }) { ForeColor = SystemColors.GrayText });
            }
            foreach (var r in s.Recent)
            {
                DateTime local = r.Time.ToLocalTime();
                string when = local.Date == DateTime.Now.Date ? local.ToString("HH:mm:ss") : local.ToString("ddd HH:mm");
                recent.Items.Add(new ListViewItem(new[] { when, r.Terminal, r.Text, r.How }));
            }
            recent.EndUpdate();
        }
        FitColumns();

        var parts = new List<string>();
        parts.Add("Phone link: " + (linked && Bridge.LinkSource != null ? Bridge.LinkSource : linked ? "yes" : "missing"));
        if (linked) parts.Add(s.WifiPeer != null ? "Wi-Fi link to phone: connected (" + s.WifiPeer + ")" : "Wi-Fi link to phone: not connected");
        if (linked)
        {
            parts.Add(!s.PushConfigured ? "Firebase backup: not set up" :
                s.PushOk == false ? "Firebase backup: not reachable (" + s.PushError + ")" :
                "Firebase backup: ready" + (s.PushDirect ? "" : " (phone's address not known yet)"));
        }
        if (s.RelayOk == true) parts.Add("relay reachable (checked " + s.RelayCheckedAt.ToLocalTime().ToString("HH:mm") + ")");
        else if (s.RelayOk == false) parts.Add("relay not reachable");
        if (s.LastCheckIn != DateTime.MinValue) parts.Add("last check-in to your phone " + s.LastCheckIn.ToLocalTime().ToString("HH:mm"));
        parts.Add("alerts today: " + s.SentToday);
        parts.Add("version " + Bridge.AppVersion);
        if (s.Problem != null) parts.Add(s.Problem);
        info.Text = string.Join("   ·   ", parts);
    }

    /// <summary>Draws the window with sample data to a PNG (and the three tray icons under it), to check the layout.</summary>
    public static int Snapshot(string path)
    {
        var s = new Bridge.Status();
        s.Terminals.Add(new Bridge.TerminalStatus { Name = "City Traders Imperium", Open = false });
        s.Terminals.Add(new Bridge.TerminalStatus { Name = "FTMO Global Markets", Open = false });
        s.Terminals.Add(new Bridge.TerminalStatus { Name = "Fusion Markets", Open = true });
        s.Terminals.Add(new Bridge.TerminalStatus { Name = "LiteFinance", Open = false });
        s.Terminals.Add(new Bridge.TerminalStatus { Name = "Ultima Markets", Open = false });
        s.RelayOk = true;
        s.RelayCheckedAt = DateTime.UtcNow;
        s.WifiPeer = "192.168.1.23";
        s.PushConfigured = true;
        s.PushDirect = true;
        s.PushOk = true;
        s.LastCheckIn = DateTime.UtcNow.AddMinutes(-4);
        s.SentToday = 7;
        s.Recent.Add(new Bridge.SentRecord { Time = DateTime.UtcNow.AddMinutes(-1), Terminal = "Fusion Markets", Text = "SMA engulf: M5 CHFJPY SELL | engulfing after SMA20 touch, below PP", How = "details, no ring" });
        s.Recent.Add(new Bridge.SentRecord { Time = DateTime.UtcNow.AddMinutes(-1), Terminal = "Fusion Markets", Text = "SMA engulf: M5 CADJPY SELL | engulfing after SMA20 touch  (+1 more)", How = "instant" });
        s.Recent.Add(new Bridge.SentRecord { Time = DateTime.UtcNow.AddMinutes(-9), Terminal = "Your PC", Text = "Test alarm from your PC. If your phone rang, the link works.", How = "test" });

        var form = new StatusForm(() => { }, () => { }, () => true, b => { });
        form.StartPosition = FormStartPosition.Manual;
        form.Location = new Point(-4000, -4000);
        form.Show();
        form.Render(s, Verdict.Of(s, true), true);
        Application.DoEvents();
        int iconRow = form.S(48);
        using (var bmp = new Bitmap(form.Width, form.Height + iconRow))
        {
            using (Graphics g = Graphics.FromImage(bmp)) g.Clear(Color.White);
            form.DrawToBitmap(bmp, new Rectangle(0, 0, form.Width, form.Height));
            using (Graphics g = Graphics.FromImage(bmp))
            {
                int x = form.S(10);
                foreach (Color c in new[] { Icons.Ok, Icons.Warn, Icons.Bad, Icons.Brand })
                {
                    foreach (int size in new[] { 16, 32 })
                    {
                        using (Bitmap icon = Icons.Bell(size, c)) g.DrawImage(icon, x, form.Height + form.S(8));
                        x += size + form.S(10);
                    }
                }
            }
            bmp.Save(path, ImageFormat.Png);
        }
        form.Dispose();
        return 0;
    }
}

static class Icons
{
    public static readonly Color Brand = Color.FromArgb(0x15, 0x65, 0xC0);
    public static readonly Color Ok = Color.FromArgb(0x2E, 0x7D, 0x32);
    public static readonly Color Warn = Color.FromArgb(0xE6, 0x51, 0x00);
    public static readonly Color Bad = Color.FromArgb(0xC6, 0x28, 0x28);

    [DllImport("user32.dll")]
    static extern bool DestroyIcon(IntPtr handle);

    /// <summary>A solid white bell on a coloured circle; bold enough to read at 16 pixels.</summary>
    public static Bitmap Bell(int size, Color circle)
    {
        var bmp = new Bitmap(size, size, PixelFormat.Format32bppArgb);
        using (Graphics g = Graphics.FromImage(bmp))
        {
            g.SmoothingMode = SmoothingMode.AntiAlias;
            g.PixelOffsetMode = PixelOffsetMode.HighQuality;
            g.Clear(Color.Transparent);
            using (var brush = new SolidBrush(circle)) g.FillEllipse(brush, 0f, 0f, size - 0.5f, size - 0.5f);
            float k = size;
            using (var bell = new GraphicsPath())
            {
                // Body: straight-ish sides, rounded top, flared rim. Coordinates are fractions of the icon.
                bell.StartFigure();
                bell.AddLine(0.27f * k, 0.66f * k, 0.31f * k, 0.44f * k);
                bell.AddBezier(0.31f * k, 0.44f * k, 0.32f * k, 0.29f * k, 0.40f * k, 0.22f * k, 0.50f * k, 0.22f * k);
                bell.AddBezier(0.50f * k, 0.22f * k, 0.60f * k, 0.22f * k, 0.68f * k, 0.29f * k, 0.69f * k, 0.44f * k);
                bell.AddLine(0.69f * k, 0.44f * k, 0.73f * k, 0.66f * k);
                bell.AddLine(0.73f * k, 0.66f * k, 0.79f * k, 0.72f * k);
                bell.AddLine(0.79f * k, 0.72f * k, 0.21f * k, 0.72f * k);
                bell.CloseFigure();
                g.FillPath(Brushes.White, bell);
            }
            g.FillEllipse(Brushes.White, 0.45f * k, 0.15f * k, 0.10f * k, 0.10f * k); // knob
            g.FillEllipse(Brushes.White, 0.42f * k, 0.70f * k, 0.16f * k, 0.12f * k); // clapper
        }
        return bmp;
    }

    public static Icon Tray(int size, Color circle)
    {
        using (Bitmap bmp = Bell(size, circle)) return ToIcon(bmp);
    }

    public static Icon Window()
    {
        using (Bitmap bmp = Bell(32, Brand)) return ToIcon(bmp);
    }

    static Icon ToIcon(Bitmap bmp)
    {
        IntPtr handle = bmp.GetHicon();
        try
        {
            using (Icon temp = Icon.FromHandle(handle)) return (Icon)temp.Clone();
        }
        finally
        {
            DestroyIcon(handle);
        }
    }

    /// <summary>Writes the program's .ico (16–256 px; 256 as PNG, the rest as 32-bit bitmaps).</summary>
    public static void SaveAppIcon(string path)
    {
        int[] sizes = { 16, 20, 24, 32, 40, 48, 64, 256 };
        var images = new List<byte[]>();
        foreach (int size in sizes)
        {
            using (Bitmap bmp = Bell(size, Brand)) images.Add(size >= 256 ? Png(bmp) : Dib(bmp));
        }
        using (var w = new BinaryWriter(File.Create(path)))
        {
            w.Write((short)0);
            w.Write((short)1);
            w.Write((short)sizes.Length);
            int offset = 6 + 16 * sizes.Length;
            for (int i = 0; i < sizes.Length; i++)
            {
                w.Write((byte)(sizes[i] >= 256 ? 0 : sizes[i]));
                w.Write((byte)(sizes[i] >= 256 ? 0 : sizes[i]));
                w.Write((byte)0);
                w.Write((byte)0);
                w.Write((short)1);
                w.Write((short)32);
                w.Write(images[i].Length);
                w.Write(offset);
                offset += images[i].Length;
            }
            foreach (byte[] image in images) w.Write(image);
        }
    }

    static byte[] Png(Bitmap bmp)
    {
        using (var ms = new MemoryStream())
        {
            bmp.Save(ms, ImageFormat.Png);
            return ms.ToArray();
        }
    }

    static byte[] Dib(Bitmap bmp)
    {
        int s = bmp.Width;
        using (var ms = new MemoryStream())
        using (var w = new BinaryWriter(ms))
        {
            w.Write(40);
            w.Write(s);
            w.Write(s * 2); // colour rows + mask rows
            w.Write((short)1);
            w.Write((short)32);
            w.Write(0);
            w.Write(0);
            w.Write(0);
            w.Write(0);
            w.Write(0);
            w.Write(0);
            for (int y = s - 1; y >= 0; y--)
            {
                for (int x = 0; x < s; x++)
                {
                    Color c = bmp.GetPixel(x, y);
                    w.Write(c.B);
                    w.Write(c.G);
                    w.Write(c.R);
                    w.Write(c.A);
                }
            }
            w.Write(new byte[((s + 31) / 32) * 4 * s]); // AND mask: unused with alpha
            w.Flush();
            return ms.ToArray();
        }
    }
}
