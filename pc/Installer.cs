// Installing, updating and removing MT5 PC Alarm for Windows, and "start when I log in".
//
// - The app lives in %USERPROFILE%\MT5PcAlarm\MT5PcAlarm.exe (not AppData: the Claude desktop app's writes
//   to AppData are virtualised, and Windows must see the file).
// - Starting at log-in is a Task Scheduler task "MT5 PC Alarm" (not a Run registry key, for the same reason).
// - Shortcuts "MT5 PC Alarm" on the desktop and in the Start menu open its window.
// - Replaces the older script-installed version (task "MT5 PC Alarm bridge", MT5PcAlarmBridge.exe and the
//   "Test MT5 phone alarm" desktop shortcut).

using System;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Security;
using System.Security.Principal;
using System.Text;
using System.Threading;
using System.Windows.Forms;

static class Installer
{
    const string TaskName = "MT5 PC Alarm";
    const string OldTaskName = "MT5 PC Alarm bridge";
    const string ShortcutName = "MT5 PC Alarm.lnk";
    const string OldShortcutName = "Test MT5 phone alarm.lnk";

    public static int InstallFromHere(bool quiet)
    {
        string self = Application.ExecutablePath;
        string sourceLink = Path.Combine(Path.GetDirectoryName(self), "link.txt");
        string installedLink = Path.Combine(Program.InstallDir, "link.txt");
        if (!Bridge.HasBakedLink && !File.Exists(sourceLink) && !File.Exists(installedLink))
        {
            Tell("This copy of MT5 PC Alarm isn't linked to your phone app, so it can't send alerts.\n\n" +
                "Download MT5-PC-Alarm-Windows.exe from your GitHub Releases page and run that one.", MessageBoxIcon.Error, quiet);
            return 2;
        }

        bool update = File.Exists(Program.InstalledExe);
        if (!quiet)
        {
            string question = update
                ? "Update MT5 PC Alarm on this PC to version " + Bridge.AppVersion + "?\n\nIt keeps your log and carries on where it left off."
                : "Install MT5 PC Alarm on this PC?\n\nIt sends every alert from MetaTrader 5 on this PC to the MT5 PC Alarm app on your " +
                  "phone. It runs in the background – look for the bell icon by the clock – and starts by itself when you " +
                  "log in to Windows.";
            if (MessageBox.Show(question, Program.AppName, MessageBoxButtons.YesNo, MessageBoxIcon.Question) != DialogResult.Yes) return 1;
        }

        try
        {
            StopRunningCopies();
            Directory.CreateDirectory(Program.InstallDir);
            CopyWithRetries(self, Program.InstalledExe);
            if (!File.Exists(installedLink) && File.Exists(sourceLink)) File.Copy(sourceLink, installedLink);
            RemoveOldVersion();
            if (!SetAutostart(true)) Bridge.Log("Couldn't set MT5 PC Alarm to start at log-in.");
            CreateShortcuts();
            Bridge.Log((update ? "Updated to" : "Installed") + " version " + Bridge.AppVersion + ".");
        }
        catch (Exception e)
        {
            Tell("Couldn't " + (update ? "update" : "install") + " MT5 PC Alarm: " + e.Message, MessageBoxIcon.Error, quiet);
            return 3;
        }

        if (quiet)
        {
            // Through Task Scheduler, so it runs on its own rather than as a child of whatever installed it.
            if (Schtasks("/Run /TN \"" + TaskName + "\"") != 0) StartInstalled("--autostart");
        }
        else
        {
            StartInstalled("");
        }
        return 0;
    }

    public static int Uninstall(bool quiet)
    {
        if (!quiet && MessageBox.Show(
                "Remove MT5 PC Alarm from this PC?\n\nAlerts from this PC will no longer reach your phone. Its log stays in " +
                Program.InstallDir + ".", Program.AppName, MessageBoxButtons.YesNo, MessageBoxIcon.Question) != DialogResult.Yes)
        {
            return 1;
        }
        StopRunningCopies();
        SetAutostart(false);
        RemoveOldVersion();
        foreach (string folder in ShortcutFolders()) TryDelete(Path.Combine(folder, ShortcutName));
        TryDelete(Path.Combine(Program.InstallDir, "state.txt"));
        if (string.Equals(Application.ExecutablePath, Program.InstalledExe, StringComparison.OrdinalIgnoreCase))
        {
            // A running program can't delete itself: let a hidden command do it a moment after this exits.
            Process.Start(new ProcessStartInfo("cmd.exe", "/c ping -n 4 127.0.0.1 > nul & del \"" + Program.InstalledExe + "\"")
            {
                CreateNoWindow = true,
                UseShellExecute = false,
            });
        }
        else
        {
            TryDelete(Program.InstalledExe);
        }
        Bridge.Log("Removed from this PC.");
        Tell("MT5 PC Alarm was removed from this PC.", MessageBoxIcon.Information, quiet);
        return 0;
    }

    // ---- Start at log-in -------------------------------------------------------------------------

    public static bool IsAutostartOn()
    {
        return Schtasks("/Query /TN \"" + TaskName + "\"") == 0;
    }

    public static bool SetAutostart(bool on)
    {
        if (!on) return Schtasks("/Delete /TN \"" + TaskName + "\" /F") == 0 || !IsAutostartOn();
        string user = WindowsIdentity.GetCurrent().Name;
        string xml =
            "<?xml version=\"1.0\" encoding=\"UTF-16\"?>\r\n" +
            "<Task version=\"1.2\" xmlns=\"http://schemas.microsoft.com/windows/2004/02/mit/task\">\r\n" +
            "  <RegistrationInfo><Description>Starts MT5 PC Alarm when you log in: it sends MetaTrader 5 alerts from this PC to your phone.</Description></RegistrationInfo>\r\n" +
            "  <Triggers><LogonTrigger><Enabled>true</Enabled><UserId>" + SecurityElement.Escape(user) + "</UserId><Delay>PT10S</Delay></LogonTrigger></Triggers>\r\n" +
            "  <Principals><Principal id=\"Author\"><UserId>" + SecurityElement.Escape(user) + "</UserId><LogonType>InteractiveToken</LogonType><RunLevel>LeastPrivilege</RunLevel></Principal></Principals>\r\n" +
            "  <Settings>\r\n" +
            "    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>\r\n" +
            "    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>\r\n" +
            "    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>\r\n" +
            "    <AllowHardTerminate>true</AllowHardTerminate>\r\n" +
            "    <StartWhenAvailable>true</StartWhenAvailable>\r\n" +
            "    <RunOnlyIfNetworkAvailable>false</RunOnlyIfNetworkAvailable>\r\n" +
            "    <IdleSettings><StopOnIdleEnd>false</StopOnIdleEnd><RestartOnIdle>false</RestartOnIdle></IdleSettings>\r\n" +
            "    <AllowStartOnDemand>true</AllowStartOnDemand>\r\n" +
            "    <Enabled>true</Enabled>\r\n" +
            "    <Hidden>false</Hidden>\r\n" +
            "    <RunOnlyIfIdle>false</RunOnlyIfIdle>\r\n" +
            "    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>\r\n" +
            "    <Priority>5</Priority>\r\n" +
            "  </Settings>\r\n" +
            "  <Actions Context=\"Author\"><Exec><Command>" + SecurityElement.Escape(Program.InstalledExe) + "</Command>" +
            "<Arguments>--autostart</Arguments><WorkingDirectory>" + SecurityElement.Escape(Program.InstallDir) + "</WorkingDirectory></Exec></Actions>\r\n" +
            "</Task>\r\n";
        string file = Path.Combine(Path.GetTempPath(), "MT5PcAlarm-task.xml");
        File.WriteAllText(file, xml, Encoding.Unicode);
        try
        {
            return Schtasks("/Create /TN \"" + TaskName + "\" /XML \"" + file + "\" /F") == 0;
        }
        finally
        {
            TryDelete(file);
        }
    }

    // ---- Helpers ---------------------------------------------------------------------------------

    /// <summary>Asks a running copy to quit (it listens for this), then makes sure no copy is left.</summary>
    static void StopRunningCopies()
    {
        Program.Signal(Program.QuitEventName);
        int me = Process.GetCurrentProcess().Id;
        DateTime giveUp = DateTime.UtcNow.AddSeconds(10);
        while (true)
        {
            var running = Process.GetProcesses().Where(p => p.Id != me && IsOurs(p)).ToList();
            if (running.Count == 0) break;
            if (DateTime.UtcNow > giveUp)
            {
                foreach (var p in running)
                {
                    try
                    {
                        p.Kill();
                        p.WaitForExit(5000);
                    }
                    catch (Exception)
                    {
                        // Already gone.
                    }
                }
                break;
            }
            Thread.Sleep(300);
        }
        // The script-installed version from before.
        foreach (var p in Process.GetProcessesByName("MT5PcAlarmBridge"))
        {
            try
            {
                p.Kill();
                p.WaitForExit(5000);
            }
            catch (Exception)
            {
                // Already gone.
            }
        }
    }

    static bool IsOurs(Process p)
    {
        try
        {
            return string.Equals(p.MainModule.FileName, Program.InstalledExe, StringComparison.OrdinalIgnoreCase);
        }
        catch (Exception)
        {
            return false;
        }
    }

    static void RemoveOldVersion()
    {
        Schtasks("/Delete /TN \"" + OldTaskName + "\" /F");
        TryDelete(Path.Combine(Program.InstallDir, "MT5PcAlarmBridge.exe"));
        TryDelete(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory), OldShortcutName));
    }

    static void CopyWithRetries(string from, string to)
    {
        for (int attempt = 1; ; attempt++)
        {
            try
            {
                File.Copy(from, to, true);
                return;
            }
            catch (IOException)
            {
                if (attempt >= 10) throw;
                Thread.Sleep(500);
            }
        }
    }

    static string[] ShortcutFolders()
    {
        return new[]
        {
            Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory),
            Environment.GetFolderPath(Environment.SpecialFolder.Programs),
        };
    }

    /// <summary>"MT5 PC Alarm" shortcuts that open the window (through Windows Script Host, which every Windows has).</summary>
    static void CreateShortcuts()
    {
        try
        {
            Type shellType = Type.GetTypeFromProgID("WScript.Shell");
            object shell = Activator.CreateInstance(shellType);
            foreach (string folder in ShortcutFolders())
            {
                if (string.IsNullOrEmpty(folder) || !Directory.Exists(folder)) continue;
                object link = shellType.InvokeMember("CreateShortcut", BindingFlags.InvokeMethod, null, shell,
                    new object[] { Path.Combine(folder, ShortcutName) });
                Type linkType = link.GetType();
                linkType.InvokeMember("TargetPath", BindingFlags.SetProperty, null, link, new object[] { Program.InstalledExe });
                linkType.InvokeMember("WorkingDirectory", BindingFlags.SetProperty, null, link, new object[] { Program.InstallDir });
                linkType.InvokeMember("Description", BindingFlags.SetProperty, null, link,
                    new object[] { "Sends your MetaTrader 5 alerts to your phone" });
                linkType.InvokeMember("Save", BindingFlags.InvokeMethod, null, link, null);
            }
        }
        catch (Exception e)
        {
            Bridge.Log("Couldn't create the shortcuts: " + e.Message);
        }
    }

    static void StartInstalled(string arguments)
    {
        try
        {
            Process.Start(new ProcessStartInfo(Program.InstalledExe, arguments) { WorkingDirectory = Program.InstallDir });
        }
        catch (Exception e)
        {
            Bridge.Log("Couldn't start the installed copy: " + e.Message);
        }
    }

    /// <summary>Runs schtasks.exe without a window; returns its exit code (0 = done).</summary>
    static int Schtasks(string arguments)
    {
        try
        {
            var start = new ProcessStartInfo("schtasks.exe", arguments)
            {
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
            };
            using (var p = Process.Start(start))
            {
                p.StandardOutput.ReadToEnd();
                p.StandardError.ReadToEnd();
                if (!p.WaitForExit(20000)) return -1;
                return p.ExitCode;
            }
        }
        catch (Exception)
        {
            return -1;
        }
    }

    static void TryDelete(string file)
    {
        try
        {
            if (File.Exists(file)) File.Delete(file);
        }
        catch (Exception)
        {
            // Not important.
        }
    }

    static void Tell(string text, MessageBoxIcon icon, bool quiet)
    {
        if (quiet) Bridge.Log(text.Replace("\n", " "));
        else MessageBox.Show(text, Program.AppName, MessageBoxButtons.OK, icon);
    }
}
