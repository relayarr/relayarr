# TEMPORARY : Setup's pages as pictures, and a move said yes to by another administrator.
param([string]$What)
$ErrorActionPreference = 'Stop'
$new = (Resolve-Path "try\Relayarr-Setup-$env:V.exe").Path; $old = (Resolve-Path 'try\Relayarr-Setup-0.1.25.exe').Path
$silent = '/VERYSILENT', '/SUPPRESSMSGBOXES', '/NORESTART'
$od = "$env:ProgramData\Relayarr"; $op = "$env:ProgramFiles\Relayarr"; $data = "$env:LOCALAPPDATA\Relayarr"
$sid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
function Answers { try { (Invoke-WebRequest -UseBasicParsing 'http://127.0.0.1:8789/health' -TimeoutSec 3).Content } catch { $null } }
function Until([string]$w, [int]$s, [scriptblock]$h) { $t = [Diagnostics.Stopwatch]::StartNew(); while (-not (& $h)) { if ($t.Elapsed.TotalSeconds -gt $s) { throw "FAILED: $w" }; Start-Sleep -Milliseconds 500 }; "ok: $w ($([int]$t.Elapsed.TotalSeconds) s)" }
function Old { Start-Process $old -ArgumentList $silent -Wait; Until 'the service answers' 180 { Answers } }
if ($What -match 'signout') {
    # A second person of this PC, signed in to a desktop of their own over its own remote desktop, and signed out of it.
    $plain = 'Aa1!' + [guid]::NewGuid().ToString('N').Substring(0, 20)
    New-LocalUser member -Password (ConvertTo-SecureString $plain -AsPlainText -Force) | Out-Null
    Add-LocalGroupMember Users member; Add-LocalGroupMember 'Remote Desktop Users' member
    Set-ItemProperty 'HKLM:\System\CurrentControlSet\Control\Terminal Server' fDenyTSConnections 0
    Set-ItemProperty 'HKLM:\System\CurrentControlSet\Control\Terminal Server\WinStations\RDP-Tcp' UserAuthentication 0
    New-Item -Force 'HKCU:\Software\Microsoft\Terminal Server Client' | Out-Null
    Set-ItemProperty 'HKCU:\Software\Microsoft\Terminal Server Client' AuthenticationLevelOverride 0 -Type DWord
    Start-Service TermService
    cmdkey /generic:TERMSRV/127.0.0.2 /user:member /pass:$plain | Out-Null
    function Session { $l = (quser 2>$null) -match '^[ >]member '; if ($l) { [int]([regex]::Match("$l", ' (\d+) +(Active|Disc)').Groups[1].Value) } }
    function Connect { Start-Process mstsc -ArgumentList '/v:127.0.0.2'; Until 'they are signed in' 120 { Session }; Start-Sleep 15; quser }
    function AsThem([string]$exe, [string]$with) {
        Register-ScheduledTask -Force -TaskName theirs -Action (New-ScheduledTaskAction -Execute $exe -Argument $with) -Principal (New-ScheduledTaskPrincipal -UserId member -LogonType Interactive) | Out-Null
        Start-ScheduledTask theirs; Start-Sleep 2; while ((Get-ScheduledTask theirs).State -eq 'Running') { Start-Sleep 1 }; "theirs: $((Get-ScheduledTaskInfo theirs).LastTaskResult)"
    }
    function Theirs { $all = Get-Process -IncludeUserName | Where-Object UserName -like '*\member'; Write-Host "theirs running: $($all.ProcessName -join ' ')"; ($all | Where-Object ProcessName -in 'explorer', 'sihost', 'taskhostw' | Select-Object -First 1).Id }
    Connect
    Copy-Item $new C:\Users\Public\Setup.exe; Copy-Item (Resolve-Path try\Relayarr-cut.exe) C:\Users\Public\Cut.exe
    $their = 'C:\Users\member\AppData\Local'; $log = "$their\Relayarr\logs\relayarr.log"
    AsThem C:\Users\Public\Setup.exe "$silent"
    Until 'it answers, as them' 120 { Answers }
    foreach ($try in 1, 2) {
        if ($try -eq 2) { Connect; Until 'it starts as they sign in again' 120 { Answers } }
        $w = [Diagnostics.Stopwatch]::StartNew(); logoff (Session)
        Until 'they are signed out' 120 { -not (Session) }; "signed out in $($w.Elapsed)"
        Until 'it has stopped' 5 { -not (Answers) }
        Get-Content $log -Tail 6; Get-Content $log -Tail 1
        if ((Get-Content $log -Tail 1) -notmatch 'Stopped') { 'FAILED: it was ended instead' }
    }
    Get-Process mstsc -ErrorAction SilentlyContinue | Stop-Process
    Connect
    AsThem "$their\Programs\Relayarr\unins000.exe" "$silent"; Start-Sleep 10; Remove-Item -Recurse -Force "$their\Relayarr"
    # A move for them, whose yes is another administrator's; and signed out of part way, which changes nothing.
    Old
    Set-Content "$od\kept.txt" 'kept'
    $bytes = New-Object byte[] 1048576; foreach ($i in 1..3) { $s = [IO.File]::Create("$od\big$i.db"); foreach ($m in 1..1024) { $s.Write($bytes, 0, $bytes.Length) }; $s.Dispose() }
    AsThem C:\Users\Public\Setup.exe "$silent /MOVING"
    $pidOf = Theirs
    $p = Start-Process C:\Users\Public\Setup.exe -ArgumentList ($silent + "/MOVE=$pidOf") -PassThru
    "for $pidOf"
    try { Until 'it copies' 60 { Test-Path "$their\Relayarr.moving" } } catch { Get-Content "$op\logs\move.log" -ErrorAction SilentlyContinue; Get-ItemProperty HKLM:\SOFTWARE\Relayarr\Move -ErrorAction SilentlyContinue; Get-CimInstance Win32_Process | Where-Object Name -match 'relayarr|java|setup' | Select-Object Name, CommandLine | Format-List; throw }
    logoff (Session); $p.WaitForExit(); "Setup: $($p.ExitCode)"
    Until 'the service is back' 180 { (Get-Service Relayarr).Status -eq 'Running' -and (Answers) }
    Get-Content "$op\logs\move.log"
    if ($What -eq 'signout-other') {
        # Made for me meanwhile, whose is then the one that stays.
        $p = Start-Process $new -ArgumentList $silent -PassThru -Wait; "Setup, for me: $($p.ExitCode)"
        Until 'the service is gone' 180 { -not (Get-Service Relayarr -ErrorAction SilentlyContinue) }
        Until 'it answers' 20 { Answers }
        Get-ItemProperty HKLM:\SOFTWARE\Relayarr\Move\Left\*
        if (-not (Test-Path "$their\Programs\Relayarr\unins000.exe")) { throw 'FAILED: theirs waits for them' }
        Connect
        Until 'what was left in their profile goes as they sign in' 400 { -not (Test-Path "$their\Relayarr.moving") -and -not (Test-Path "$their\Programs\Relayarr") -and -not (Get-ScheduledTask Relayarr-Move -ErrorAction SilentlyContinue) }
        Until 'mine answers still' 20 { Answers }
        Get-Content "$data\kept.txt"; Get-ChildItem $their -Filter Relayarr*
        Until 'the old program is gone' 60 { -not (Test-Path $op) }
        if (Test-Path HKLM:\SOFTWARE\Relayarr) { throw 'FAILED: nothing is left written down' }
        (Get-CimInstance Win32_Process -Filter "Name='java.exe'" | ForEach-Object { (Invoke-CimMethod $_ -MethodName GetOwner).User })
        return
    }
    Connect
    Until 'what was left in their profile goes as they sign in' 400 { -not (Test-Path "$their\Relayarr.moving") -and -not (Test-Path "$their\Programs\Relayarr") -and -not (Get-ScheduledTask Relayarr-Move -ErrorAction SilentlyContinue) }
    AsThem C:\Users\Public\Setup.exe "$silent /MOVING"
    $pidOf = Theirs
    $p = Start-Process C:\Users\Public\Setup.exe -ArgumentList ($silent + "/MOVE=$pidOf") -PassThru -Wait; "Setup: $($p.ExitCode)"
    Until 'the old program is gone' 180 { -not (Test-Path $op) }
    Until 'it answers' 20 { Answers }; (Get-Content "$their\Relayarr\kept.txt"); Get-Content "$their\Relayarr\logs\move.log"
    (Get-CimInstance Win32_Process -Filter "Name='java.exe'" | ForEach-Object { (Invoke-CimMethod $_ -MethodName GetOwner).User })
    return
}
Add-Type -AssemblyName System.Drawing, System.Windows.Forms
Add-Type @'
using System; using System.Text; using System.Collections.Generic; using System.Runtime.InteropServices;
public static class W {
  public delegate bool P(IntPtr h, IntPtr l);
  [DllImport("user32.dll")] static extern bool EnumWindows(P p, IntPtr l);
  [DllImport("user32.dll")] static extern bool EnumChildWindows(IntPtr h, P p, IntPtr l);
  [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr h);
  [DllImport("user32.dll")] static extern bool IsWindowEnabled(IntPtr h);
  [DllImport("user32.dll", CharSet=CharSet.Unicode)] static extern int GetWindowText(IntPtr h, StringBuilder s, int n);
  [DllImport("user32.dll", CharSet=CharSet.Unicode)] static extern int GetClassName(IntPtr h, StringBuilder s, int n);
  [DllImport("user32.dll")] public static extern bool PostMessage(IntPtr h, uint m, IntPtr w, IntPtr l);
  [DllImport("user32.dll")] static extern bool PrintWindow(IntPtr h, IntPtr dc, uint f);
  [DllImport("user32.dll")] static extern bool GetWindowRect(IntPtr h, out R r);
  public struct R { public int L, T, Rt, B; }
  static string T(IntPtr h) { var s = new StringBuilder(500); GetWindowText(h, s, 500); return s.ToString(); }
  static string C(IntPtr h) { var s = new StringBuilder(200); GetClassName(h, s, 200); return s.ToString(); }
  public static IntPtr Wizard() { IntPtr f = IntPtr.Zero; EnumWindows((h,l)=>{ if (IsWindowVisible(h) && C(h)=="TWizardForm") { f=h; return false; } return true; }, IntPtr.Zero); return f; }
  public static IntPtr Button(IntPtr w, string t) { IntPtr f = IntPtr.Zero; EnumChildWindows(w, (h,l)=>{ if (IsWindowVisible(h) && IsWindowEnabled(h) && T(h).Replace("&","")==t) { f=h; return false; } return true; }, IntPtr.Zero); return f; }
  public static string All(IntPtr w) { var a = new List<string>(); EnumChildWindows(w, (h,l)=>{ if (IsWindowVisible(h) && T(h)!="") a.Add(C(h)+": "+T(h)); return true; }, IntPtr.Zero); return string.Join("\n", a); }
  public static void Shot(IntPtr h, string file) { R r; GetWindowRect(h, out r); using (var b = new System.Drawing.Bitmap(r.Rt-r.L, r.B-r.T)) { using (var g = System.Drawing.Graphics.FromImage(b)) { var dc = g.GetHdc(); PrintWindow(h, dc, 2); g.ReleaseHdc(dc); } b.Save(file); } }
}
'@ -ReferencedAssemblies System.Drawing
New-Item -ItemType Directory -Force pictures | Out-Null
function Walk([string]$Exe, [string]$Name) {
    $p = Start-Process $Exe -PassThru
    $n = 0; $until = (Get-Date).AddMinutes(8)
    while ((Get-Date) -lt $until) {
        Start-Sleep -Milliseconds 700
        $w = [W]::Wizard(); if ($w -eq [IntPtr]::Zero) { if ($n -gt 0 -and $p.HasExited) { return }; continue }
        $b = 'Install','Next','Finish' | ForEach-Object { [W]::Button($w, $_) } | Where-Object { $_ -ne [IntPtr]::Zero } | Select-Object -First 1
        if (-not $b) { if ($n -eq 1) { [W]::Shot($w, "pictures\$Name-installing.png") }; continue }
        Start-Sleep 1
        $n++; [W]::Shot($w, "pictures\$Name-$n.png"); "== $Name-$n"; [W]::All($w)
        if ([W]::Button($w, 'Finish') -ne [IntPtr]::Zero) { Get-Process | Where-Object { $_.MainWindowHandle -eq $w } | Stop-Process; return }
        [void][W]::PostMessage($b, 0xF5, [IntPtr]::Zero, [IntPtr]::Zero)
        Start-Sleep 1
    }
    throw 'Setup never finished'
}
Add-Type -Name D -Namespace U -MemberDefinition '[DllImport("user32.dll")] public static extern bool SetProcessDPIAware();'
Set-ItemProperty 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\Winlogon' AutoAdminLogon '0'
function Listen([string]$Says) {
    Start-Job -ArgumentList $Says { param($Says); $l = New-Object Net.HttpListener; $l.Prefixes.Add('http://127.0.0.1:8789/'); $l.Start()
        while ($true) { $c = $l.GetContext(); $b = [Text.Encoding]::UTF8.GetBytes($Says); $c.Response.OutputStream.Write($b, 0, $b.Length); $c.Response.Close() } }
}
switch ($What) {
    'pictures' { Walk $new 'new' }
    'found-pictures' {
        foreach ($one in 'Sonarr', 'Radarr', 'Prowlarr') { New-Item -ItemType Directory -Force "$env:ProgramData\$one" | Out-Null; Set-Content "$env:ProgramData\$one\config.xml" '<Config><ApiKey>x</ApiKey></Config>' }
        New-Item -ItemType Directory -Force "$env:LOCALAPPDATA\sabnzbd" | Out-Null; Set-Content "$env:LOCALAPPDATA\sabnzbd\sabnzbd.ini" '[misc]'
        Walk $new 'found'; Walk $new 'update'
    }
    'moved-pictures' {
        New-Item -Force 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\PasswordLess\Device' | Out-Null
        Set-ItemProperty 'HKLM:\SOFTWARE\Microsoft\Windows NT\CurrentVersion\PasswordLess\Device' DevicePasswordLessBuildVersion 2 -Type DWord
        Old; Walk $new 'move'
        Get-ChildItem "$env:TEMP", "$env:SystemRoot\SystemTemp" -Filter 'is-*' -Force | ForEach-Object { icacls $_.FullName }
    }
    'endings' {
        $job = Listen 'hello'; Start-Sleep 5; Walk $new 'port'; $job | Stop-Job
        Start-Process "$env:LOCALAPPDATA\Programs\Relayarr\unins000.exe" -ArgumentList $silent -Wait; Start-Sleep 8
        $job = Listen '{"ok":true,"versionCode":1}'; Start-Sleep 5; Walk $new 'someone-else'; $job | Stop-Job
        Start-Process "$env:LOCALAPPDATA\Programs\Relayarr\unins000.exe" -ArgumentList $silent -Wait; Start-Sleep 8
        Walk (Resolve-Path try\not-let-in.exe).Path 'not-let-in'
        Start-Process "$env:LOCALAPPDATA\Programs\Relayarr\unins000.exe" -ArgumentList $silent -Wait; Start-Sleep 8
        Walk (Resolve-Path try\Relayarr-broken.exe).Path 'not-started'
        Start-Process "$env:LOCALAPPDATA\Programs\Relayarr\unins000.exe" -ArgumentList $silent -Wait; Start-Sleep 8
    }
    'nothing-runs' {
        Old
        New-LocalUser sam -NoPassword | Out-Null
        sc.exe config Relayarr obj= '.\sam' password= 'not-it'
        Walk (Resolve-Path try\Relayarr-broken.exe).Path 'nothing-runs'
        Start-Sleep 15
        if (-not (Test-Path "$env:LOCALAPPDATA\Programs\Relayarr\unins000.exe") -or -not (Test-Path "$op\unins000.exe")) { throw 'FAILED: both stay' }
        Get-Content "$op\logs\move.log"
    }
    'busy' {
        Old
        $m = New-Object Threading.Mutex $true, 'Global\Relayarr-Move'
        $p = Start-Process $new -PassThru; $until = (Get-Date).AddSeconds(60)
        while ((Get-Date) -lt $until) {
            Start-Sleep 1; $w = [W]::Wizard(); if ($w -eq [IntPtr]::Zero) { continue }
            $b = 'Install','Next' | ForEach-Object { [W]::Button($w, $_) } | Where-Object { $_ -ne [IntPtr]::Zero } | Select-Object -First 1
            if ($b) { [void][W]::PostMessage($b, 0xF5, [IntPtr]::Zero, [IntPtr]::Zero) }
        }
        [W]::Shot($w, 'pictures\busy.png'); [W]::All($w)
        if (Test-Path "$env:LOCALAPPDATA\Programs\Relayarr\Relayarr.exe") { throw 'FAILED: nothing is installed meanwhile' }
        $m.ReleaseMutex()
    }
    'endings-moves' {
        Old
        foreach ($one in 'turned-down', 'no-space') { Walk (Resolve-Path "try\$one.exe").Path $one; Start-Sleep 15 }
        New-Item -ItemType Junction "$od\backups-elsewhere" -Target C:\Windows\Fonts | Out-Null
        Walk $new 'linked'; Start-Sleep 15; [IO.Directory]::Delete("$od\backups-elsewhere")
        New-Item -ItemType Directory C:\Videos | Out-Null; icacls C:\Videos /inheritance:r /grant 'NT SERVICE\Relayarr:(OI)(CI)M' | Out-Null
        $was = Get-Content "$od\relayarr.env"; Add-Content "$od\relayarr.env" 'RELAYARR_MEDIA=C:\Videos'
        Walk $new 'folder'; Start-Sleep 15; Set-Content "$od\relayarr.env" $was
        Walk (Resolve-Path try\Relayarr-broken.exe).Path 'failed'
    }
}
