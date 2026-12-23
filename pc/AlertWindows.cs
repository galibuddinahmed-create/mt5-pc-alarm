// Watches MetaTrader 5's "Alert" window: the dialog MT5 opens (or updates) the moment an indicator, EA or
// script calls Alert(...). It's a standard Windows dialog (#32770, title "Alert") with a list
// (SysListView32 "Alerts", one row per alert) and a text box holding the newest message. MT5 updates it at
// once, while its log file only reaches the disk 25-40 seconds later.
//
// Only the number of rows and the newest message can be read: MT5 draws the list's cells itself and
// doesn't hand out their text (LVM_GETITEMTEXT returns nothing, checked 2026-11-18). Nothing in MT5 is
// changed. C# 5 (compiled by the .NET Framework 4 csc.exe that comes with Windows).

using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using System.Text;

class AlertWindow
{
    public IntPtr Window, List, Edit;
    public uint Pid;
    /// <summary>Closing the Alert window only hides it; its list keeps the earlier alerts.</summary>
    public bool Visible;
}

static class AlertWindows
{
    const uint WM_GETTEXT = 0x000D, WM_GETTEXTLENGTH = 0x000E;
    const uint LVM_GETITEMCOUNT = 0x1004;
    const uint SMTO_ABORTIFHUNG = 0x0002;
    const uint TimeoutMs = 1000;

    delegate bool EnumProc(IntPtr hwnd, IntPtr lParam);

    [DllImport("user32.dll")] static extern bool EnumWindows(EnumProc callback, IntPtr lParam);
    [DllImport("user32.dll")] static extern bool EnumChildWindows(IntPtr parent, EnumProc callback, IntPtr lParam);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetWindowText(IntPtr hwnd, StringBuilder text, int max);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetClassName(IntPtr hwnd, StringBuilder text, int max);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr hwnd, out uint pid);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr hwnd);
    [DllImport("user32.dll")] static extern bool IsWindow(IntPtr hwnd);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    static extern IntPtr SendMessageTimeout(IntPtr hwnd, uint msg, IntPtr wParam, IntPtr lParam, uint flags, uint timeout, out IntPtr result);
    [DllImport("user32.dll", CharSet = CharSet.Unicode, EntryPoint = "SendMessageTimeoutW")]
    static extern IntPtr SendMessageTimeoutText(IntPtr hwnd, uint msg, IntPtr wParam, StringBuilder lParam, uint flags, uint timeout, out IntPtr result);

    /// <summary>
    /// The Alert windows of the given MT5 processes, hidden ones too: when you close the Alert window MT5
    /// only hides it, keeping its earlier rows, and shows it again with one more row at the next alert.
    /// Counting from the hidden window's rows is what stops those earlier alerts looking new.
    /// </summary>
    public static List<AlertWindow> Find(ICollection<uint> pids)
    {
        var found = new List<AlertWindow>();
        EnumWindows((hwnd, l) =>
        {
            uint pid;
            GetWindowThreadProcessId(hwnd, out pid);
            if (!pids.Contains(pid)) return true;
            if (ClassOf(hwnd) != "#32770" || TitleOf(hwnd) != "Alert") return true;
            var window = new AlertWindow { Window = hwnd, Pid = pid, Visible = IsWindowVisible(hwnd) };
            EnumChildWindows(hwnd, (child, l2) =>
            {
                string cls = ClassOf(child);
                if (cls == "SysListView32" && window.List == IntPtr.Zero) window.List = child;
                else if (cls == "Edit" && window.Edit == IntPtr.Zero) window.Edit = child;
                return true;
            }, IntPtr.Zero);
            if (window.List != IntPtr.Zero) found.Add(window);
            return true;
        }, IntPtr.Zero);
        return found;
    }

    /// <summary>False once MT5 has closed the window for good.</summary>
    public static bool Exists(IntPtr hwnd)
    {
        return IsWindow(hwnd);
    }

    /// <summary>Rows in the alert list (one per alert), or -1 if MT5 didn't answer.</summary>
    public static int RowCount(IntPtr list)
    {
        IntPtr result;
        if (SendMessageTimeout(list, LVM_GETITEMCOUNT, IntPtr.Zero, IntPtr.Zero, SMTO_ABORTIFHUNG, TimeoutMs, out result) == IntPtr.Zero) return -1;
        return result.ToInt32();
    }

    /// <summary>The newest alert's message. Null if MT5 didn't answer.</summary>
    public static string TextOf(IntPtr hwnd)
    {
        if (hwnd == IntPtr.Zero) return null;
        IntPtr length;
        if (SendMessageTimeout(hwnd, WM_GETTEXTLENGTH, IntPtr.Zero, IntPtr.Zero, SMTO_ABORTIFHUNG, TimeoutMs, out length) == IntPtr.Zero) return null;
        int len = length.ToInt32();
        if (len < 0) return null;
        var text = new StringBuilder(len + 2);
        IntPtr copied;
        if (SendMessageTimeoutText(hwnd, WM_GETTEXT, (IntPtr)text.Capacity, text, SMTO_ABORTIFHUNG, TimeoutMs, out copied) == IntPtr.Zero) return null;
        return text.ToString();
    }

    static string ClassOf(IntPtr hwnd)
    {
        var text = new StringBuilder(64);
        GetClassName(hwnd, text, text.Capacity);
        return text.ToString();
    }

    static string TitleOf(IntPtr hwnd)
    {
        var text = new StringBuilder(64);
        GetWindowText(hwnd, text, text.Capacity);
        return text.ToString();
    }
}
