// MT5 PC Alarm for Windows: a small tray app that sends every MetaTrader 5 alert on this PC to the
// MT5 PC Alarm phone app (Bridge.cs does the work, TrayApp.cs is the icon and window).
//
// One file does everything. Double-click the downloaded MT5-PC-Alarm-Windows.exe and it offers to install
// itself in %USERPROFILE%\MT5PcAlarm (or update the copy there), set itself to start when you log in to
// Windows, and add "MT5 PC Alarm" shortcuts to the desktop and Start menu. The installed copy runs in the
// background with a bell icon by the clock.
//
//   (no arguments)        installed copy: run and show the window; any other copy: install / update
//   --autostart           run without showing the window (how Windows starts it at log-in)
//   --install --quiet     install / update without asking
//   --uninstall [--quiet] remove it from this PC (keeps the log)
//   --portable            run from where it is, using link.txt next to it (for testing)
//   --test                send a test alarm to the phone, then exit (exit code 0 = sent)
//   --check-link          exit code 0 = linked (and the same link as %USERPROFILE%\MT5PcAlarm\link.txt if
//                         that exists), 2 = not linked, 3 = a different link; sends nothing
//   --vector F            write the encryption test vector (fixed test key) to file F
//   --selftest            check the Wi-Fi link's proofs against fixed values (exit code 0 = right)
//   --direct-peer H:P     (with --portable, for tests) connect to H:P instead of searching the Wi-Fi
//   --make-icon F         write the app icon to F (.ico)
//   --snapshot F          draw the window with sample data to F (.png), for checking its layout
//
// C# 5 for the .NET Framework 4 compiler that comes with Windows; see build.ps1.

using System;
using System.IO;
using System.Linq;
using System.Net;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;

static class Program
{
    public const string AppName = "MT5 PC Alarm";
    public static readonly string InstallDir =
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "MT5PcAlarm");
    public static readonly string InstalledExe = Path.Combine(InstallDir, "MT5PcAlarm.exe");

    // A --portable copy (for tests) has its own, so it can run next to the installed app.
    static string instance = "Local\\MT5PcAlarm";
    static string MutexName { get { return instance; } }
    public static string ShowEventName { get { return instance + ".Show"; } }
    public static string QuitEventName { get { return instance + ".Quit"; } }

    [DllImport("user32.dll")]
    static extern bool SetProcessDPIAware();

    [STAThread]
    static int Main(string[] args)
    {
        ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
        string self = Application.ExecutablePath;
        bool portable = Has(args, "--portable");
        if (portable) instance += ".Portable";
        Bridge.Init(portable ? Path.GetDirectoryName(self) : InstallDir);

        if (Has(args, "--vector")) return Bridge.WriteVector(After(args, "--vector"));
        if (Has(args, "--selftest")) return Bridge.SelfTest();
        if (Has(args, "--direct-peer"))
        {
            string[] hp = After(args, "--direct-peer").Split(':');
            DirectLink.FixedPeer = new IPEndPoint(IPAddress.Parse(hp[0]), int.Parse(hp[1]));
        }
        if (Has(args, "--make-icon"))
        {
            Icons.SaveAppIcon(After(args, "--make-icon"));
            return 0;
        }
        if (Has(args, "--test"))
        {
            if (!Bridge.LoadLink()) return 2;
            Bridge.InitPush();
            // Only with --direct-peer: a second link from here would take the phone's from the running app.
            if (DirectLink.FixedPeer != null) Bridge.StartWifiOnly(5000);
            return Bridge.SendTest() == null ? 0 : 1;
        }
        if (Has(args, "--check-link")) return Bridge.CheckLink(Path.Combine(InstallDir, "link.txt"));

        try
        {
            SetProcessDPIAware();
        }
        catch (Exception)
        {
            // Older Windows: the window is just a little blurry.
        }
        Application.EnableVisualStyles();
        Application.SetCompatibleTextRenderingDefault(false);

        if (Has(args, "--snapshot")) return StatusForm.Snapshot(After(args, "--snapshot"));
        if (Has(args, "--uninstall")) return Installer.Uninstall(Has(args, "--quiet"));

        bool installedCopy = string.Equals(Path.GetFullPath(self), Path.GetFullPath(InstalledExe), StringComparison.OrdinalIgnoreCase);
        if (!installedCopy && !portable) return Installer.InstallFromHere(Has(args, "--quiet"));
        return Run(args);
    }

    static int Run(string[] args)
    {
        bool first;
        var mutex = new Mutex(true, MutexName, out first);
        if (!first && Has(args, "--restarted"))
        {
            // Restarting after an error: wait for the old copy to finish closing.
            try
            {
                first = mutex.WaitOne(15000);
            }
            catch (AbandonedMutexException)
            {
                first = true;
            }
        }
        if (!first)
        {
            // Already running: bring its window up instead (unless Windows is just starting it again).
            if (!Has(args, "--autostart")) Signal(ShowEventName);
            return 0;
        }

        Application.SetUnhandledExceptionMode(UnhandledExceptionMode.CatchException);
        Application.ThreadException += (s, e) => Bridge.Log("Window error: " + e.Exception);
        AppDomain.CurrentDomain.UnhandledException += (s, e) => RestartAfterCrash(e.ExceptionObject as Exception);

        bool linked = Bridge.LoadLink();
        if (linked) Bridge.Start();
        else Bridge.Log("Not linked to the phone app: no built-in link and no link.txt in " + Bridge.Folder + ".");
        Application.Run(new TrayApp(!Has(args, "--autostart"), linked));
        GC.KeepAlive(mutex);
        return 0;
    }

    static void RestartAfterCrash(Exception e)
    {
        Bridge.Log("Crashed, restarting: " + e);
        try
        {
            System.Diagnostics.Process.Start(Application.ExecutablePath, "--autostart --restarted");
        }
        catch (Exception)
        {
            // Nothing more we can do; Windows starts it again at the next log-in.
        }
        Environment.Exit(1);
    }

    /// <summary>Sets a named event that a running copy listens for (show its window, or quit for an update).</summary>
    public static bool Signal(string eventName)
    {
        try
        {
            using (var e = EventWaitHandle.OpenExisting(eventName))
            {
                e.Set();
                return true;
            }
        }
        catch (Exception)
        {
            return false;
        }
    }

    static bool Has(string[] args, string flag)
    {
        return args.Any(a => string.Equals(a, flag, StringComparison.OrdinalIgnoreCase));
    }

    static string After(string[] args, string flag)
    {
        for (int i = 0; i < args.Length - 1; i++)
        {
            if (string.Equals(args[i], flag, StringComparison.OrdinalIgnoreCase)) return args[i + 1];
        }
        throw new ArgumentException(flag + " needs a file name after it.");
    }
}
