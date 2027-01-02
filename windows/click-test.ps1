<#
.SYNOPSIS
  Clicks through Setup as a person does, on a PC that's thrown away after: what it says before Windows asks, its last page and
  that page's X, an update and its button, and the uninstaller's last words. Keeps a picture of each in pictures\.
.EXAMPLE
    windows/click-test.ps1 -Setup build\windows\Relayarr-Setup-0.1.9000.exe -Theme dark
#>
param([Parameter(Mandatory)][string]$Setup, [ValidateSet('light', 'dark')][string]$Theme = 'light')
$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Drawing
Add-Type @'
using System; using System.Collections.Generic; using System.Runtime.InteropServices; using System.Text;
public static class Win {
  public delegate bool Each(IntPtr w, IntPtr p);
  [DllImport("user32.dll")] static extern bool EnumWindows(Each e, IntPtr p);
  [DllImport("user32.dll")] static extern bool EnumChildWindows(IntPtr w, Each e, IntPtr p);
  [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetClassName(IntPtr w, StringBuilder s, int n);
  [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern IntPtr SendMessage(IntPtr w, int m, IntPtr a, StringBuilder s);
  [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern IntPtr SendMessage(IntPtr w, int m, IntPtr a, string s);
  [DllImport("user32.dll")] public static extern bool PostMessage(IntPtr w, int m, IntPtr a, IntPtr b);
  [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr w);
  [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr w);
  [DllImport("user32.dll")] public static extern bool SetProcessDPIAware();
  [DllImport("dwmapi.dll")] static extern int DwmGetWindowAttribute(IntPtr w, int a, out Rect r, int n);
  [DllImport("user32.dll")] static extern bool GetWindowRect(IntPtr w, out Rect r);
  [StructLayout(LayoutKind.Sequential)] public struct Rect { public int Left, Top, Right, Bottom; }
  public static Rect Frame(IntPtr w) { Rect r; if (DwmGetWindowAttribute(w, 9, out r, 16) != 0) GetWindowRect(w, out r); return r; }
  public static Rect Place(IntPtr w) { Rect r; GetWindowRect(w, out r); return r; }
  public static IntPtr[] Tops() { var l = new List<IntPtr>(); EnumWindows((w, p) => { if (IsWindowVisible(w)) l.Add(w); return true; }, IntPtr.Zero); return l.ToArray(); }
  public static IntPtr[] Inside(IntPtr t) { var l = new List<IntPtr>(); EnumChildWindows(t, (w, p) => { if (IsWindowVisible(w)) l.Add(w); return true; }, IntPtr.Zero); return l.ToArray(); }
  public static string Kind(IntPtr w) { var s = new StringBuilder(256); GetClassName(w, s, 256); return s.ToString(); }
  public static string Text(IntPtr w) { var s = new StringBuilder(2048); SendMessage(w, 13, (IntPtr)2048, s); return s.ToString(); }
  public static void Type(IntPtr w, string s) { SendMessage(w, 12, IntPtr.Zero, s); }
}
'@
[void][Win]::SetProcessDPIAware()
New-Item -ItemType Directory -Force pictures | Out-Null
# Windows' own theme, which Setup follows.
$personalize = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize'
if (-not (Test-Path $personalize)) { New-Item -Force $personalize | Out-Null }
Set-ItemProperty $personalize AppsUseLightTheme ([int]($Theme -eq 'light'))
function Wait-For($what, $test) {
    $end = (Get-Date).AddSeconds(60)
    while ((Get-Date) -lt $end) { $got = & $test; if ($got) { return $got }; Start-Sleep -Milliseconds 300 }
    Save-Screen "failed-$Theme" $null
    [Win]::Tops() | ForEach-Object { "$([Win]::Kind($_)): $([Win]::Text($_))" } | Write-Host
    throw "No $what"
}
function Save-Screen($name, $window) {
    Start-Sleep 1
    $r = if ($window) { [Win]::Frame($window) } else { $x = New-Object Win+Rect; $x.Right = 1024; $x.Bottom = 768; $x }
    $bitmap = New-Object Drawing.Bitmap ($r.Right - $r.Left), ($r.Bottom - $r.Top)
    [Drawing.Graphics]::FromImage($bitmap).CopyFromScreen($r.Left, $r.Top, 0, 0, $bitmap.Size)
    $bitmap.Save("$PWD\pictures\$name.png")
    Write-Host "$name $($bitmap.Width)x$($bitmap.Height)"
}

function Get-Wizard { Wait-For 'wizard' { [Win]::Tops() | Where-Object { [Win]::Kind($_) -eq 'TWizardForm' } | Select-Object -First 1 } }
function Get-Button($window, $like) { [Win]::Inside($window) | Where-Object { [Win]::Kind($_) -match 'Button' -and ([Win]::Text($_) -replace '&') -like $like } | Select-Object -First 1 }
function Push($window, $like) { $b = Wait-For "button $like" { Get-Button $window $like }; [void][Win]::PostMessage($b, 0xF5, 0, 0) }
function Get-Box($not) { [Win]::Tops() | Where-Object { $_ -ne $not -and [Win]::Kind($_) -in '#32770', 'TMessageForm', 'TTaskDialogForm' -and -not (@([Win]::Inside($_) | ForEach-Object { [Win]::Text($_) }) -match 'paging file') } | Select-Object -First 1 }
function Say-All($window) { [Win]::Inside($window) | ForEach-Object { [Win]::Text($_) } | Where-Object { $_ } | ForEach-Object { Write-Host "  | $_" } }
function Get-Browsers { $found = @(Get-CimInstance Win32_Process | Where-Object { $_.Name -in 'msedge.exe', 'chrome.exe', 'iexplore.exe', 'firefox.exe' -and $_.CommandLine -match ':8789' }); $found | ForEach-Object { Write-Host "  browser: $($_.CommandLine)" }; $found.Count }
function Check($what, $so) { if ($so) { Write-Host "ok: $what" } else { Write-Host "FAILED: $what"; $script:failed = $true } }
$failed = $false
function Wait-Last($wizard) {
    $end = (Get-Date).AddMinutes(5)
    while (-not (Get-Button $wizard 'Open Relayarr') -and -not (Get-Button $wizard 'Close')) { if ((Get-Date) -gt $end) { Save-Screen "stuck-$Theme" $wizard; Say-All $wizard; throw 'No last page' }; Start-Sleep 1 }
}

Write-Host '--- a first install'
Start-Process $Setup | Out-Null
$wizard = Get-Wizard
[void][Win]::SetForegroundWindow($wizard)
Save-Screen "1-folders-$Theme" $wizard
Push $wizard 'Next*'
[void](Wait-For 'Install' { Get-Button $wizard 'Install' })
Save-Screen "2-ready-$Theme" $wizard
Push $wizard 'Install'
$end = (Get-Date).AddMinutes(4)
while (-not ($box = Get-Box $wizard)) { if ((Get-Date) -gt $end) { Save-Screen "stuck-$Theme" $null; throw 'It never said why Windows asks' }; Start-Sleep -Milliseconds 500 }
[void][Win]::SetForegroundWindow($box)
Save-Screen "3-why-$Theme" $box
Say-All $box
[void][Win]::PostMessage($box, 0x111, 1, 0)
Start-Sleep 2
if ([Win]::Tops() -contains $box) { [Reflection.Assembly]::LoadWithPartialName('System.Windows.Forms') | Out-Null; [void][Win]::SetForegroundWindow($box); [Windows.Forms.SendKeys]::SendWait('{ENTER}') }
Wait-Last $wizard
[void][Win]::SetForegroundWindow($wizard)
Save-Screen "4-last-$Theme" $wizard
Say-All $wizard
Check 'the last page has one button' (@([Win]::Inside($wizard) | Where-Object { [Win]::Kind($_) -match 'Button' }).Count -eq 1)
Check 'and no checkbox' (@([Win]::Inside($wizard) | Where-Object { [Win]::Kind($_) -match 'CheckList' }).Count -eq 0)
$before = Get-Browsers
[void][Win]::PostMessage($wizard, 0x112, 0xF060, 0)
[void](Wait-For 'its end' { -not ([Win]::Tops() -contains $wizard) })
Start-Sleep 5
Check 'its X closes it and opens nothing' ((Get-Browsers) -eq $before)
Check 'Relayarr answers' ((Invoke-WebRequest -UseBasicParsing http://127.0.0.1:8789/couchdog/source).StatusCode -eq 200)

Write-Host '--- again, over itself'
Start-Process $Setup | Out-Null
$wizard = Get-Wizard
Push $wizard 'Next*'
[void](Wait-For 'Install' { Get-Button $wizard 'Install' })
Push $wizard 'Install'
Wait-Last $wizard
Check 'Windows isn''t asked again' (-not (Get-Box $wizard))
Push $wizard 'Open Relayarr'
[void](Wait-For 'its end' { -not ([Win]::Tops() -contains $wizard) })
Start-Sleep 8
Check 'its button opens a browser' ((Get-Browsers) -gt $before)
Get-Process msedge, chrome, iexplore, firefox -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue

Write-Host '--- uninstalled'
Set-ItemProperty 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\Winlogon' AutoAdminLogon 1
Start-Process "$env:LOCALAPPDATA\Programs\Relayarr\unins000.exe" | Out-Null
$box = Wait-For 'its question' { Get-Box $null }
Say-All $box
Push $box 'Yes'
[void](Wait-For 'its answer' { -not ([Win]::Tops() -contains $box) })
$asked = $box
$box = $null
$end = (Get-Date).AddMinutes(3)
$n = 0
while ($n -lt 2 -and (Get-Date) -lt $end) {
    $box = Get-Box $asked
    if ($box) {
        $n++
        [void][Win]::SetForegroundWindow($box)
        Save-Screen "5-uninstalled-$n-$Theme" $box
        Say-All $box
        [void][Win]::PostMessage($box, 0x10, 0, 0)
        [void](Wait-For 'its end' { -not ([Win]::Tops() -contains $box) })
    }
    Start-Sleep -Milliseconds 500
}
Check 'the uninstaller''s two last words' ($n -eq 2)
Check 'the data is where it says' (Test-Path "$env:LOCALAPPDATA\Relayarr\settings.json", "$env:LOCALAPPDATA\Relayarr\state.json" | Where-Object { $_ })
if ($failed) { exit 1 }
