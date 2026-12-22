# Run by test-run.iss through run.iss's Run, as Setup runs its commands: looks at each window Setup's process
# (-SetupPid) shows while Setup waits on this command (hidden ones Inno keeps disabled anyway). Exits 0 when every one
# is enabled and answers within two seconds, 1 when one is disabled (Inno's Exec with ewWaitUntilTerminated disables
# the wizard while it waits, so it can't be moved), 3 when one doesn't answer, 2 when Setup shows no window, 4 when
# this script couldn't look (Add-Type failed: Windows PowerShell's does with a TEMP whose path has a letter outside the
# ANSI code page).
param([int]$SetupPid)

try {
Add-Type @'
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
public static class SetupWindows {
    delegate bool EnumProc(IntPtr hWnd, IntPtr lParam);
    [DllImport("user32.dll")] static extern bool EnumWindows(EnumProc proc, IntPtr lParam);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);
    [DllImport("user32.dll")] public static extern bool IsWindowEnabled(IntPtr hWnd);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr hWnd);
    [DllImport("user32.dll")] static extern IntPtr SendMessageTimeout(IntPtr hWnd, uint msg, IntPtr w, IntPtr l, uint flags, uint ms, out IntPtr result);
    public static List<IntPtr> Of(uint pid) {
        var found = new List<IntPtr>();
        EnumWindows((h, l) => { uint p; GetWindowThreadProcessId(h, out p); if (p == pid && IsWindowVisible(h)) found.Add(h); return true; }, IntPtr.Zero);
        return found;
    }
    // WM_NULL, SMTO_ABORTIFHUNG: what Windows itself sends to see whether a window answers.
    public static bool Answers(IntPtr hWnd) {
        IntPtr result;
        return SendMessageTimeout(hWnd, 0, IntPtr.Zero, IntPtr.Zero, 2, 2000, out result) != IntPtr.Zero;
    }
}
'@ -ErrorAction Stop
} catch {
    Write-Host "Couldn't look at Setup's windows: $_"
    exit 4
}

$windows = [SetupWindows]::Of([uint32]$SetupPid)
if ($windows.Count -eq 0) { exit 2 }
foreach ($window in $windows) {
    if (-not [SetupWindows]::IsWindowEnabled($window)) { exit 1 }
    if (-not [SetupWindows]::Answers($window)) { exit 3 }
}
exit 0
