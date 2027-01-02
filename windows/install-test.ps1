<#
.SYNOPSIS
  Installs Relayarr's Setup for whoever runs this, and checks it as they'd meet it: it runs as them, comes back when it
  ends, updates and uninstalls (-Scenario fresh), and takes over from the Windows service it was before, keeping its
  data (the others, which need -OldSetup, a release's that installed a service).

  Only on a PC nobody uses, signed in, with no Relayarr on it: a CI runner. It installs, moves and removes.

    windows/install-test.ps1 -Setups <folder> -Version 0.1.99 [-OldSetup Relayarr-Setup-0.1.27.exe -Scenario moved]

  -Setups has Relayarr-Setup-<version>.exe, and build-test-installers.ps1's two.

  Scenarios, each on a PC of its own:
    fresh            installed, its server and then its starter ended, signed out of, updated over itself, by itself and
                     after an update that was cut off, uninstalled
    moved            the service moved by Setup, run by hand, over a Relayarr of theirs from before
    by-itself        the same by a Setup run as SYSTEM, for whoever is signed in
    not-theirs       the same, when who installed it isn't who is signed in: the service runs on as it was
    linked           a folder of its data is a link, which a move doesn't follow: the service runs on as it was
    port             its port is another, as something else has Relayarr's own
    ports-new        each of its ports taken as it's installed new, by a program, by one Windows won't name and by Windows itself:
                     Setup says which, tries again when asked, and never waits for what can't start
    ports-update     the same as it's updated, and as it starts by itself
    service-held     Windows keeps the service listed after it's deleted, as something has it open: it has moved all the same
    orphaned         what Setup waits for is ended, and the move is made all the same: Setup takes nothing away
    someone-elses    another person's, cut off, isn't forgotten as one is made for whoever runs Setup now
    service-gone     cut off, and the old one then uninstalled by hand: the new one, all that's left, stays and runs
    uninstalled      the service uninstalled by hand, its data kept: a new install can't bring that over, says so and runs, and
                     one that can does, once, and only then calls it an old copy
    service-broken   cut off, and the service then can't start: the new one is let run, and once it answers it has moved
    service-dead     the service can't be started again, nor the new one (-Setup is one whose server is broken): both stay,
                     and once the service can, it's the one that does
    stuck-again      the same, and Setup, one that works, run again: the new one is tried on the very data that was moved
    not-moved        the new one doesn't start (-Setup is one whose server is broken): the service runs on as it was
    not-moved-by-itself   the same by a Setup run as SYSTEM
    cut-again        cut off, and Setup run again at once: it's moved, unless what was cut off can't be put right yet
    cut-before, cut-trying, cut-undo, cut-after, cut-leaving   the move is cut off at each of its steps, as by a power cut, and by its own program
                     being ended: undone before the new one has answered, finished after (-Setup is one that can be cut
                     off: build-starter.ps1 -Cut; for cut-undo, its server broken too)
    apps             installed beside apps of their own: Relayarr's four run as them, seen by nobody, and theirs stay as they were
    apps-moved       the service moved with its four apps, their keys and history, and its pairing with Couchdog, after it
                     updated itself to this version, which then says to run Setup
    library          the service's library, changed by them and by Couchdog's service, whichever of the two moves first
#>
param(
    [Parameter(Mandatory = $true)][string]$Setups,
    [Parameter(Mandatory = $true)][string]$Version,
    [string]$OldSetup,
    [ValidateSet('fresh', 'moved', 'by-itself', 'not-theirs', 'linked', 'port', 'ports-new', 'ports-update', 'service-held', 'orphaned', 'someone-elses', 'service-gone', 'uninstalled', 'service-broken', 'service-dead', 'stuck-again', 'cut-again', 'not-moved', 'not-moved-by-itself', 'cut-before', 'cut-trying', 'cut-undo', 'cut-after', 'cut-leaving', 'apps', 'apps-moved', 'library')][string]$Scenario = 'fresh'
)
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
Set-StrictMode -Version Latest

# The one each scenario needs.
$name = if ($Scenario -match '^not-moved|^cut-undo$|^service-dead$|^stuck-again$') { 'Relayarr-broken' } elseif ($Scenario -match '^cut-|^orphaned$|^service-gone$|^service-broken$') { 'Relayarr-cut' } else { "Relayarr-Setup-$Version" }
$Setup = (Resolve-Path -LiteralPath (Join-Path $Setups "$name.exe")).Path
if ($OldSetup) { $OldSetup = (Resolve-Path -LiteralPath $OldSetup).Path }
$program = "$env:LOCALAPPDATA\Programs\Relayarr"
$data = "$env:LOCALAPPDATA\Relayarr"
$starter = "$program\Relayarr.exe"
$sid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
$oldProgram = "$env:ProgramFiles\Relayarr"
$oldData = "$env:ProgramData\Relayarr"
$oldKey = 'HKLM:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\{5C3B8E2A-7F14-4C2B-9E61-2B7D0A9F4E31}_is1'
$moveKey = 'HKLM:\SOFTWARE\Relayarr'
$cutKey = 'HKLM:\SOFTWARE\RelayarrTest'
$silent = '/VERYSILENT', '/SUPPRESSMSGBOXES', '/NORESTART'

$port = 8789

function Check([string]$What, $Holds) {
    if (-not $Holds) { throw "FAILED: $What" }
    Write-Host "ok: $What"
}
function Wait-Until([string]$What, [int]$Seconds, [scriptblock]$Holds) {
    $until = (Get-Date).AddSeconds($Seconds)
    while (-not (& $Holds)) {
        if ((Get-Date) -gt $until) { throw "FAILED: $What, after $Seconds s" }
        Start-Sleep -Milliseconds 500
    }
    Write-Host "ok: $What"
}
function Test-Answers { try { (Invoke-WebRequest -UseBasicParsing "http://127.0.0.1:$port/health" -TimeoutSec 3).Content -match '"versionCode"' } catch { $false } }
function Invoke-Exe([string]$Exe, [string[]]$Arguments) { (Start-Process $Exe -ArgumentList $Arguments -Wait -PassThru).ExitCode }
function Get-Java([string]$Under) { @(Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object { $_.ExecutablePath -like "$Under\*" }) }
function Get-Starter { Get-Process Relayarr -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $starter } }
function Get-Mine { (Get-ScheduledTask -ErrorAction SilentlyContinue | Where-Object { $_.TaskName -like "Relayarr-*$sid" } | Measure-Object).Count }

# Another person of this PC, who is no administrator, and their SID.
function Add-Alex {
    $password = ConvertTo-SecureString "aA1!$([guid]::NewGuid())" -AsPlainText -Force
    New-LocalUser alex -Password $password | Out-Null
    Add-LocalGroupMember -SID S-1-5-32-545 -Member alex
    $script:alex = New-Object Management.Automation.PSCredential '.\alex', $password
    (New-Object Security.Principal.NTAccount 'alex').Translate([Security.Principal.SecurityIdentifier]).Value
}
function Invoke-AsAlex([string]$Exe, [string]$Arguments, [int]$Seconds = 60) {
    $ran = Start-Process $Exe -ArgumentList $Arguments -Credential $alex -LoadUserProfile -WorkingDirectory $env:SystemDrive\ -WindowStyle Hidden -PassThru
    $null = $ran.Handle # or it has no exit code
    if (-not $ran.WaitForExit($Seconds * 1000)) { $ran.Kill(); throw "FAILED: $Exe $Arguments didn't end" }
    $ran.ExitCode
}
function Get-Access([string]$Task) { $s = New-Object -ComObject Schedule.Service; $s.Connect(); $s.GetFolder('\').GetTask($Task).GetSecurityDescriptor(5) }

# What the starter says in a window of its own, which is then closed.
function Get-Said([string]$Command) {
    Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes
    $asked = Start-Process $starter $Command -PassThru
    Wait-Until "$Command says something" 60 { $asked.Refresh(); if ($asked.HasExited) { throw "FAILED: $Command ended with $($asked.ExitCode), saying nothing" }; $asked.MainWindowHandle -ne 0 } | Out-Host
    $window = [Windows.Automation.AutomationElement]::FromHandle($asked.MainWindowHandle)
    $words = $window.FindAll('Descendants', [Windows.Automation.Condition]::TrueCondition) | ForEach-Object { $_.Current.Name }
    $asked.Kill()
    $words -join ' '
}

# A program of its own, with a name, that has PORTS until it's closed, at ADDRESS alone or at every one.
function Start-Other([int[]]$Ports, [string]$Address = '0.0.0.0') {
    $exe = "$env:SystemDrive\other\other.exe"
    if (-not (Test-Path $exe)) {
        New-Item -ItemType Directory -Force (Split-Path $exe) | Out-Null
        Add-Type -OutputAssembly $exe -OutputType ConsoleApplication -TypeDefinition @'
using System.Linq;
using System.Net;
using System.Net.Sockets;
[assembly: System.Reflection.AssemblyTitle("Example Program")]
class Other
{
    static void Main(string[] ports)
    {
        var all = ports.Skip(1).Select(p => new TcpListener(IPAddress.Parse(ports[0]), int.Parse(p))).ToList();
        all.ForEach(l => l.Start());
        System.Threading.Thread.Sleep(-1);
    }
}
'@
    }
    $other = Start-Process $exe -ArgumentList (@($Address) + $Ports) -WindowStyle Hidden -PassThru
    Wait-Until "another program has $Ports" 30 { @(Get-NetTCPConnection -State Listen -OwningProcess $other.Id -ErrorAction SilentlyContinue).Count -eq $Ports.Count } | Out-Host
    $other
}
# Windows' own hold on a port, as it sets ranges aside for Hyper-V (SIO_ACQUIRE_PORT_RESERVATION): nothing listens, and
# nobody can open it until what's given back is closed. Not netsh's excludedportrange, which a program can still open.
function Get-Hold([int]$Port) {
    $hold = New-Object Net.Sockets.Socket 'InterNetwork', 'Stream', 'Tcp'
    $hold.IOControl(-1744830364, [byte[]](($Port -shr 8), ($Port -band 255), 1, 0), (New-Object byte[] 16)) | Out-Null
    Check "Windows holds $Port, with nobody listening" (-not (Get-NetTCPConnection -State Listen -LocalPort $Port -ErrorAction SilentlyContinue)) | Out-Host
    $hold
}

# Setup with its questions on screen: waits for the one about a port, which must say WORDS, does THEN, and answers it.
# Gives what Setup ended with.
function Invoke-Asking([string]$Words, [string]$Answer, [scriptblock]$Then) {
    Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes
    if (-not ('Relayarr.Window' -as [type])) {
        Add-Type -Namespace Relayarr -Name Window -MemberDefinition '[DllImport("user32.dll")] public static extern bool PostMessage(IntPtr window, uint message, IntPtr w, IntPtr l);'
    }
    $log = "$env:TEMP\asking-$([guid]::NewGuid()).log"
    $running = Start-Process $Setup -ArgumentList '/SILENT', '/NORESTART', "/LOG=$log" -PassThru
    $null = $running.Handle
    $automation = [Windows.Automation.AutomationElement]
    # By its name alone: Inno draws its own buttons, which aren't buttons to automation, nor pressed by it.
    $button = New-Object Windows.Automation.PropertyCondition $automation::NameProperty, $Answer
    $script:press = $null
    try {
        Wait-Until "Setup asks, with $Answer" 180 {
            if ($running.HasExited) { throw "FAILED: Setup ended with $($running.ExitCode), asking nothing" }
            # Setup's wizard is another process's than the one started: Inno runs itself from a temporary file.
            foreach ($window in $automation::RootElement.FindAll('Children', [Windows.Automation.Condition]::TrueCondition)) {
                $name = try { (Get-Process -Id $window.Current.ProcessId -ErrorAction Stop).ProcessName } catch { '' }
                if ($name -notlike 'Relayarr-Setup*') { continue }
                $found = $window.FindFirst('Descendants', $button)
                if ($found) { $script:press = $found; $script:asking = $window }
            }
            $script:press
        } | Out-Host
        $said = ($asking.FindAll('Descendants', [Windows.Automation.Condition]::TrueCondition) | ForEach-Object { $_.Current.Name }) -join ' '
        Write-Host "  $said"
        Check "it says $Words" ($said -match $Words) | Out-Host
        if ($Then) { & $Then | Out-Host }
        $pattern = $null
        if ($press.TryGetCurrentPattern([Windows.Automation.InvokePattern]::Pattern, [ref]$pattern)) { $pattern.Invoke() }
        else { [Relayarr.Window]::PostMessage([IntPtr]$press.Current.NativeWindowHandle, 0xF5, [IntPtr]::Zero, [IntPtr]::Zero) | Out-Null } # BM_CLICK
        if (-not $running.WaitForExit(240000)) { throw 'FAILED: Setup ends once answered, after 240 s' }
    } catch { Get-Content $log -Tail 60 -ErrorAction SilentlyContinue | Out-Host; throw }
    $running.ExitCode
}
# Setup with nobody to answer: it must end by itself, soon, with CODE, saying WHY in its log.
function Assert-Ends([int]$Code, [string]$Why) {
    $log = "$env:TEMP\ends-$([guid]::NewGuid()).log"
    $took = [Diagnostics.Stopwatch]::StartNew()
    $ended = Invoke-Exe $Setup ($silent + "/LOG=$log")
    Write-Host "  it ended with $ended in $([int]$took.Elapsed.TotalSeconds) s"
    if ($ended -ne $Code -or ($Why -and -not ((Get-Content $log -Raw) -match $Why))) { Get-Content $log -Tail 60 | Out-Host; throw "FAILED: Setup ends with $Code, saying $Why" }
    Write-Host "ok: Setup ends with $Code$(if ($Why) { ", saying $Why" })"
    Check 'and soon' ($took.Elapsed.TotalSeconds -lt 180)
}
# Each of its ports taken in turn, and given back. BEFORE: what there is before Setup each time.
function Test-EachPort([scriptblock]$Before) {
    Write-Host '--- its page''s, by a program, which is closed when Setup asks'
    & $Before
    $other = Start-Other 8789
    Check 'Setup then installs' ((Invoke-Asking 'Example Program \(other\.exe\) is using port 8789, which Relayarr needs' 'Try again' { Stop-Process $other.Id; $other.WaitForExit() }) -eq 0)
    Assert-RunsAsMe

    Write-Host '--- Couchdog''s, by a program, which is closed only later'
    & $Before
    $other = Start-Other 8790
    Check 'Setup says it has not started' ((Invoke-Asking 'Example Program \(other\.exe\) is using port 8790' 'Not now') -eq 1)
    Check 'and it does not answer' (-not (Test-Answers))
    Stop-Process $other.Id
    Wait-Until 'it starts once that is closed, with nobody doing anything' 180 { Test-Answers }
    Assert-RunsAsMe

    Write-Host '--- Couchdog''s, by Windows itself'
    & $Before
    $hold = Get-Hold 8790
    try {
        Check 'Setup says so' ((Invoke-Asking 'Windows is holding port 8790, which Relayarr needs\.\s*Restart this PC' 'Not now') -eq 1)
        Assert-Ends 1 'Port 8790 is taken \(3\)'
    } finally { $hold.Close() }
    Wait-Until 'it starts once Windows lets go, though nobody was asked' 180 { Test-Answers }
    Assert-RunsAsMe

    Write-Host '--- its page''s, by a program Windows answers for, which it does not name'
    & $Before
    $web = New-Object Net.HttpListener
    $web.Prefixes.Add('http://127.0.0.1:8789/')
    $web.Start()
    try { Assert-Ends 1 'Port 8789 is taken \(1\) by\s' } finally { $web.Close() }

    Write-Host '--- its apps'' pages'', over HTTP and HTTPS, which move, past one that is taken too'
    & $Before
    $other = Start-Other 8792, 8797, 8799
    Assert-Ends 0
    Assert-RunsAsMe
    $its = @(Get-NetTCPConnection -State Listen | Where-Object { $_.OwningProcess -in (Get-Java $program).ProcessId }).LocalPort | Sort-Object -Unique
    Check "it listens on $its" ("$its" -eq "$((8789, 8790) + (8800..8807))")
    Check 'and its log says where' ((Get-Content "$data\logs\relayarr.log" -Raw) -match 'Port 8792 can''t be opened, so the apps'' pages open on ports 8800-8803')
    Stop-Process $other.Id
}

function Assert-RunsAsMe {
    Wait-Until 'it answers' 120 { Test-Answers }
    $java = Get-Java $program
    Check 'the launcher and the server run from the profile' ($java.Count -eq 2)
    foreach ($one in $java) {
        Check "$($one.ProcessId) runs as me" ((Invoke-CimMethod $one -MethodName GetOwnerSid).Sid -eq $sid)
        Check "$($one.ProcessId) has no window" ((Get-Process -Id $one.ProcessId).MainWindowHandle -eq 0)
    }
    Check 'its tasks are registered' ((Get-Mine) -eq 2)
    Check 'there is no service' (-not (Get-Service Relayarr -ErrorAction SilentlyContinue))
    Check 'its data is in the profile' (Test-Path "$data\logs\relayarr.log")
    Check 'with the folders Setup suggests' ((Get-Content "$data\relayarr.env") -match '^(RELAYARR_MEDIA|RELAYARR_MOVIES_FOLDER) *=')
}

# Open, Restart, Show log and Reset password, theirs alone, and what each opens is there.
function Assert-StartMenu {
    $mine = "$([Environment]::GetFolderPath('Programs'))\Relayarr"
    $names = @((Get-ChildItem $mine).Name | Sort-Object)
    Check "the Start menu has Relayarr's four" ("$names" -eq 'Open.lnk Reset password.lnk Restart.lnk Show log.lnk')
    Check 'and none of the service''s' (-not (Test-Path "$([Environment]::GetFolderPath('CommonPrograms'))\Relayarr"))
    $shell = New-Object -ComObject WScript.Shell
    foreach ($one in Get-ChildItem $mine) {
        $link = $shell.CreateShortcut($one.FullName)
        Check "$($one.BaseName) opens what's there" ((Test-Path $link.TargetPath) -and ($one.BaseName -ne 'Show log' -or (Test-Path $link.Arguments.Trim('"'))))
    }
}

function Install-Old {
    # Daytime on this PC: from 3 to 6 at night an unpaired Relayarr updates itself, which would change it half way through.
    Set-TimeZone -Id $(if ((Get-Date).ToUniversalTime().Hour -lt 9) { 'Tokyo Standard Time' } else { 'UTC' })
    Check 'the old Setup installs' ((Invoke-Exe $OldSetup $silent) -eq 0)
    Wait-Until 'the service answers' 180 { Test-Answers }
    # What only the service's account may read (writeOwnerOnly), as its apps' keys are, and a folder deeper.
    Add-Content "$oldData\relayarr.env" "RELAYARR_NAME=Ours`nRELAYARR_MDNS=false"
    New-Item -ItemType Directory "$oldData\kept\deeper" | Out-Null
    Set-Content "$oldData\kept\deeper\it.json" 'kept'
    Set-Content "$oldData\kept-to-itself.json" 'secret'
    # The owner first: after the other, an administrator may no longer change it.
    icacls "$oldData\kept-to-itself.json" /setowner 'NT SERVICE\Relayarr' | Out-Null
    if ($LASTEXITCODE) { throw 'FAILED: giving a file to the service' }
    icacls "$oldData\kept-to-itself.json" /inheritance:r /grant:r 'NT SERVICE\Relayarr:F' | Out-Null
    if ($LASTEXITCODE) { throw 'FAILED: keeping a file to the service' }
}
function Test-Task([string]$Name) { [bool](Get-ScheduledTask -TaskPath '\' -TaskName $Name -ErrorAction SilentlyContinue) }
# A Relayarr of theirs from before, which a move sets aside and a move that isn't made puts back.
function Add-Theirs { New-Item -ItemType Directory -Force $data | Out-Null; Set-Content "$data\theirs.txt" 'theirs' }

function Assert-Moved {
    Wait-Until 'nothing is left of the move' 180 { -not (Test-Task 'Relayarr-Move') -and -not (Test-Path $moveKey) -and -not (Test-Path $oldProgram) }
    Assert-RunsAsMe
    Check 'its data came along' ((Get-Content "$data\kept\deeper\it.json") -eq 'kept')
    Check 'with what only the service could read' ((Get-Content "$data\kept-to-itself.json") -eq 'secret')
    Check 'and its settings' ((Get-Content "$data\relayarr.env") -match 'RELAYARR_NAME=Ours')
    Check 'nothing is left half copied' (-not (Test-Path "$data.moving") -and -not (Test-Path "$data\moved-to-sign-in"))
    Check 'the old program is gone from Windows' (-not (Test-Path $oldKey))
    Check 'and its firewall rules' (-not (Get-NetFirewallRule -DisplayName 'Relayarr' -ErrorAction SilentlyContinue))
    Assert-StartMenu
    Check 'its old data is all kept where it was' ((Test-Path "$oldData\kept\deeper\it.json") -and (Test-Path "$oldData\logs"))
    $may = (Get-Acl $oldData).Access | ForEach-Object { $_.IdentityReference.Translate([Security.Principal.SecurityIdentifier]).Value } | Sort-Object -Unique
    Check 'for administrators alone to read' ("$may" -eq 'S-1-5-18 S-1-5-32-544')
    Check 'all of it, what only the service could read too' ((Get-Content "$oldData\kept-to-itself.json") -eq 'secret')
    Check 'other devices are let in' (Get-NetFirewallApplicationFilter -Program "$program\runtime\bin\java.exe" -ErrorAction SilentlyContinue)
    Get-Content "$data\logs\move.log"
}

function Assert-StillTheService {
    Wait-Until 'the service answers' 180 { Test-Answers }
    Check 'the service runs' ((Get-Service Relayarr).Status -eq 'Running')
    Check 'and starts with Windows' ((Get-ItemProperty 'HKLM:\SYSTEM\CurrentControlSet\Services\Relayarr').Start -eq 2)
    Check 'with its data' ((Get-Content "$oldData\kept\deeper\it.json") -eq 'kept')
    Wait-Until 'nothing is left of the move' 180 { -not (Test-Task 'Relayarr-Move') -and -not (Test-Path $moveKey) -and -not (Get-Item "$oldProgram\move-*") }
    Wait-Until 'nor of the new program' 60 { -not (Test-Path $program) }
    Check 'nothing runs as me' (-not (Get-Starter) -and -not (Get-Java $program))
    Check 'nor will' ((Get-Mine) -eq 0)
    Check 'no copy is left' (-not (Test-Path "$data\kept") -and -not (Test-Path "$data.moving"))
    Check 'with theirs from before as it was' (-not (Test-Path "$data*before-*") -and (-not (Test-Path $data) -or (Get-Content "$data\theirs.txt") -eq 'theirs'))
    Get-Content "$oldProgram\logs\move.log" -Tail 60
}

# Runs Setup and has the move cut off at STEP. As a power cut does, unless Alone: every program of Relayarr's ends, what's
# only in memory goes, and the PC starts again: the service if it starts with Windows, the move's task, then them signing in.
# THEN: what someone does before the move's task looks again.
function Invoke-CutOff([string]$Step, [switch]$Alone, [scriptblock]$Then) {
    Write-Host "--- cut off at $Step$(if ($Alone) { ', alone' })"
    New-Item -Force $cutKey | Out-Null
    Set-ItemProperty $cutKey CutAt $Step
    if ($Alone) { Set-ItemProperty $cutKey Alone 1 }
    $running = Start-Process $Setup -ArgumentList $silent -PassThru
    Wait-Until "it's cut off at $Step" 180 { (Get-ItemProperty $cutKey).PSObject.Properties['WasCutAt'] }
    if ($Alone) { $running.WaitForExit(); return }
    Start-Sleep 2
    Get-Process | Where-Object { $_.ProcessName -match '^relayarr' -or $_.ProcessName -eq 'java' } | Stop-Process -Force -ErrorAction SilentlyContinue
    if (Test-Path "$moveKey-Now") { Remove-Item "$moveKey-Now" }
    if ($Then) { & $Then }
    $service = Get-Service Relayarr -ErrorAction SilentlyContinue
    if ($service -and (Get-ItemProperty 'HKLM:\SYSTEM\CurrentControlSet\Services\Relayarr').Start -eq 2) { Start-Service Relayarr }
    foreach ($task in "Relayarr-$sid", 'Relayarr-Move') { if (Test-Task $task) { Start-ScheduledTask $task } }
}

# Back to a PC with the service on it, from wherever the last one ended.
function Reset-Old {
    if (Test-Path "$program\unins000.exe") { Invoke-Exe "$program\unins000.exe" $silent | Out-Null }
    Wait-Until 'the new one is gone' 60 { -not (Test-Path $program) -and -not (Test-Answers) }
    Remove-Item -Recurse -Force $oldData, "$data*"
    Install-Old
}

# Its update task, which puts a cut-off Setup right: update.ps1 in UNDER downloads this Setup from a list on this PC, and checks
# it, against a key made here (in place of Relayarr's, which only a release has).
# WITH, run once that's in place, starts it some other way, and waits for what it does.
function Update-Itself([string]$Under, [string]$TaskPath, [string]$TaskName, [scriptblock]$With) {
    $site = Join-Path $env:TEMP 'relayarr-test-releases'
    $rsa = New-Object Security.Cryptography.RSACryptoServiceProvider 3072
    $file = "$site\relayarr\relayarr\releases\download\v$version\Relayarr-Setup-$version.exe"
    New-Item -ItemType Directory -Force (Split-Path $file) | Out-Null
    Copy-Item $Setup $file
    $signature = [Convert]::ToBase64String($rsa.SignData([IO.File]::ReadAllBytes($file), 'SHA256'))
    New-Item -ItemType Directory -Force "$site\relayarr\relayarr\releases\latest\download" | Out-Null
    @{ versionName = $version; windows = @{ path = "/relayarr/relayarr/releases/download/v$version/Relayarr-Setup-$version.exe"; signature = $signature
        sha256 = (Get-FileHash $file -Algorithm SHA256).Hash } } | ConvertTo-Json | Set-Content "$site\relayarr\relayarr\releases\latest\download\relayarr.json"
    $modulus = [Convert]::ToBase64String($rsa.ExportParameters($false).Modulus)
    $script = Get-Content "$Under\update.ps1" -Raw
    Check 'its updater names the key it trusts' ($script -match "SigningModulus = '[^']+'")
    $script -replace "SigningModulus = '[^']+'", "SigningModulus = '$modulus'" | Set-Content "$Under\update.ps1"
    Set-Content "$Under\update-source.txt" 'http://127.0.0.1:8783'

    $server = Start-Job -ArgumentList $site {
        param($site)
        $listener = New-Object Net.HttpListener
        $listener.Prefixes.Add('http://127.0.0.1:8783/')
        $listener.Start()
        while ($true) {
            $asked = $listener.GetContext()
            if ($asked.Request.Url.AbsolutePath -eq '/done') { $asked.Response.Close(); return } # Stop-Job waits two minutes for it
            if (Test-Path "$site\down") { Remove-Item "$site\down"; $asked.Response.StatusCode = 503; $asked.Response.Close(); continue }
            $bytes = [IO.File]::ReadAllBytes((Join-Path $site $asked.Request.Url.AbsolutePath))
            if ($asked.Request.Url.AbsolutePath -like '*.json') { $asked.Response.ContentType = 'application/json' }
            $asked.Response.ContentLength64 = $bytes.Length
            $asked.Response.OutputStream.Write($bytes, 0, $bytes.Length)
            $asked.Response.Close()
        }
    }
    try {
        Wait-Until 'a list of releases is here' 30 { try { (Invoke-RestMethod 'http://127.0.0.1:8783/relayarr/relayarr/releases/latest/download/relayarr.json').versionName -eq $version } catch { $false } }
        if ($With) { & $With; return }
        $scheduler = New-Object -ComObject Schedule.Service
        $scheduler.Connect()
        $running = $scheduler.GetFolder($TaskPath).GetTask($TaskName).Run($null)
        # Followed by its process: the move takes the service's task away.
        $running.Refresh()
        $process = Get-Process -Id $running.EnginePID
        $null = $process.Handle # so its exit code is still there after
        if (-not $process.WaitForExit(600000)) { throw 'FAILED: its update ends, after 600 s' }
        Write-Host "ok: its update ends, with $($process.ExitCode)"
        $script:updated = $process.ExitCode -eq 0
    } finally {
        try { Invoke-WebRequest -UseBasicParsing 'http://127.0.0.1:8783/done' -TimeoutSec 5 | Out-Null } catch { }
        $server | Remove-Job -Force
        Get-Content "$Under\logs\update.log" -ErrorAction SilentlyContinue
    }
}

# Setup run as SYSTEM, as a PC managed from elsewhere has it: what it ended with, its log in $systemLog.
$systemLog = "$env:SystemRoot\Temp\relayarr-setup.log"
function Invoke-SetupAsSystem {
    $action = New-ScheduledTaskAction -Execute $Setup -Argument "$silent /LOG=`"$systemLog`""
    Register-ScheduledTask 'setup-test' -Action $action -Principal (New-ScheduledTaskPrincipal -UserId SYSTEM -LogonType ServiceAccount) | Out-Null
    Start-ScheduledTask 'setup-test'
    Start-Sleep 2
    Wait-Until 'Setup ends' 600 { (Get-ScheduledTask 'setup-test').State -eq 'Ready' }
    $code = (Get-ScheduledTaskInfo 'setup-test').LastTaskResult
    Unregister-ScheduledTask 'setup-test' -Confirm:$false
    Write-Host "It ended with $code"
    $code
}

# The apps -----------------------------------------------------------------------------------------------------------

$apps = @{ sonarr = 8989, 'v3'; radarr = 7878, 'v3'; prowlarr = 9696, 'v1'; sabnzbd = 8080, '' }
$page = 'http://127.0.0.1:8789'
function Get-Keys([string]$Data) { Get-Content "$Data\apps\keys.json" -Raw | ConvertFrom-Json }
function Invoke-App([string]$App, [string]$What, $Body) {
    $with = @{ Uri = "http://127.0.0.1:$($apps[$App][0])/api/$($apps[$App][1])/$What"; Headers = @{ 'X-Api-Key' = $keys.$App }; TimeoutSec = 30 }
    if ($Body) { $with.Method = 'Post'; $with.ContentType = 'application/json'; $with.Body = ($Body | ConvertTo-Json) }
    (Invoke-RestMethod @with) | Write-Output # in brackets: a list's items, not the list
}
function Invoke-Sab([string]$Mode) { Invoke-RestMethod "http://127.0.0.1:8080/api?output=json&apikey=$($keys.sabnzbd)&mode=$Mode" -TimeoutSec 10 }
function Wait-Apps([int]$Seconds) {
    Invoke-WebRequest -UseBasicParsing "$page/sign-in" -Method Post -Body @{ username = 'admin'; password = 'first password' } -SessionVariable session | Out-Null
    Wait-Until 'its four apps run' $Seconds {
        try { $script:status = (Invoke-WebRequest -UseBasicParsing "$page/apps/status" -WebSession $session -TimeoutSec 10).Content } catch { $script:status = "$_" }
        [regex]::Matches($script:status, '"state":"running"').Count -eq 4
    }
}
# Relayarr set up as its page does it, with all four of its own.
function Set-Up([string]$Data) {
    $body = @{ code = (Get-Content "$Data\setup-code").Trim(); account = @{ username = 'admin'; password = 'first password' }; run = 'sonarr', 'radarr', 'prowlarr', 'sabnzbd' }
    Invoke-RestMethod "$page/setup.json" -Method Post -ContentType 'application/json' -Body ($body | ConvertTo-Json) | ConvertTo-Json -Compress | Write-Host
    try { Wait-Apps 420 } catch { Write-Host $script:status; throw }
    $script:keys = Get-Keys $Data
    foreach ($app in 'sonarr', 'radarr', 'prowlarr') { Wait-Until "$app answers with its key" 60 { try { Invoke-App $app 'system/status' } catch { $false } } }
    Wait-Until 'SABnzbd answers with its key' 60 { try { (Invoke-Sab 'version').version } catch { $false } }
    Wait-Until 'they know each other' 180 { try { (Invoke-App 'sonarr' 'downloadclient').name -and (Invoke-App 'radarr' 'downloadclient').name -and @(Invoke-App 'prowlarr' 'applications').Count -eq 2 -and (Invoke-App 'sonarr' 'rootfolder').path } catch { $false } }
    $script:askedBefore = @(Get-Content "$env:TEMP\their-sabnzbd.log" | Where-Object { $_ -match ' /api' }).Count
}
function Get-Apps([string]$Data) { @(Get-CimInstance Win32_Process | Where-Object { $_.ExecutablePath -like "$Data\apps\*" }) }
function Assert-AppsRunAsMe {
    $running = Get-Apps $data
    $running | ForEach-Object { Write-Host "  $($_.Name) $($_.CommandLine)" }
    Check 'all four run from the profile' ($running.Count -ge 4)
    foreach ($one in $running) {
        Check "$($one.Name) runs as me" ((Invoke-CimMethod $one -MethodName GetOwnerSid).Sid -eq $sid)
        Check "$($one.Name) has no window" ((Get-Process -Id $one.ProcessId).MainWindowHandle -eq 0)
    }
    foreach ($app in $apps.Keys) {
        $at = @(Get-NetTCPConnection -State Listen -LocalPort $apps[$app][0]).LocalAddress | Sort-Object -Unique
        Check "$app answers this PC alone ($at)" (-not ($at | Where-Object { $_ -notin '127.0.0.1', '::1' }))
    }
    $ini = Get-Content "$data\sabnzbd\sabnzbd.ini"
    Check 'SABnzbd has no icon by the clock, and sends no notifications' (($ini -match '^tray_icon = 0') -and ($ini -match '^acenter_enable = 0'))
    # Each file is checked by itself: Windows lets anyone past a folder that's closed to them.
    Wait-Until "nobody else here can read the apps' data" 30 {
        $script:open = foreach ($one in 'sonarr', 'radarr', 'prowlarr', 'sabnzbd' | ForEach-Object { Get-Item "$data\$_"; Get-ChildItem -Recurse -Force "$data\$_" -ErrorAction SilentlyContinue }) {
            # One may have gone meanwhile: a database's journal.
            try { $may = (Get-Acl -LiteralPath $one.FullName -ErrorAction Stop).Access } catch { continue }
            if ($may | Where-Object { $_.IdentityReference.Translate([Security.Principal.SecurityIdentifier]).Value -notin $sid, 'S-1-3-4', 'S-1-5-18', 'S-1-5-32-544' }) { $one.FullName }
        }
        -not $script:open
    }
    Check 'nobody else here can reach its data' (-not ((Get-Acl $data).Access | Where-Object { $_.IdentityReference.Translate([Security.Principal.SecurityIdentifier]).Value -notin $sid, 'S-1-5-18', 'S-1-5-32-544' }))
}

# Someone else of this PC, who tries to get at the three's keys all through what WHILE does: every few milliseconds, the
# files they're in and the folders themselves. They must be refused each time, and never because there was nothing there.
function Watch-Keys([string]$Data, [scriptblock]$While) {
    $dir = 'C:\watch'; New-Item -ItemType Directory -Force $dir | Out-Null
    icacls $dir /grant 'alex:(OI)(CI)M' | Out-Null
    Remove-Item "$dir\*.txt"
    Set-Content "$dir\open.xml" '<ApiKey>for anyone</ApiKey>'
    if (-not (Test-Path "$dir\watch.exe")) {
        Add-Type -OutputAssembly "$dir\watch.exe" -OutputType ConsoleApplication -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
class Watch
{
    static void Main(string[] args)
    {
        string dir = AppDomain.CurrentDomain.BaseDirectory;
        var all = new List<string> { Path.Combine(dir, "open.xml") };
        foreach (string app in new[] { "sonarr", "radarr", "prowlarr" })
            foreach (string one in new[] { "", "config.xml", app + ".db", app + ".db-wal", "logs\\" + app + ".txt", "relayarr-run.log" }) all.Add(one == "" ? Path.Combine(args[0], app) + "\\" : Path.Combine(args[0], app, one));
        var got = all.ToDictionary(a => a, a => 0); var refused = all.ToDictionary(a => a, a => 0);
        long rounds = 0;
        File.WriteAllText(Path.Combine(dir, "watching.txt"), "");
        while (!File.Exists(Path.Combine(dir, "done.txt")))
        {
            foreach (string one in all)
                try
                {
                    if (one.EndsWith("\\")) Directory.EnumerateFileSystemEntries(one).Any();
                    else using (var file = new FileStream(one, FileMode.Open, FileAccess.Read, FileShare.ReadWrite | FileShare.Delete)) file.ReadByte();
                    got[one]++;
                }
                catch (UnauthorizedAccessException) { refused[one]++; }
                catch (IOException) { }
            rounds++;
            System.Threading.Thread.Sleep(2);
        }
        File.WriteAllLines(Path.Combine(dir, "said.txt"), all.Select(a => got[a] + "|" + refused[a] + "|" + a).Concat(new[] { "rounds|" + rounds }));
    }
}
'@
    }
    $watching = Start-Process "$dir\watch.exe" -ArgumentList $Data -Credential $alex -WorkingDirectory C:\ -WindowStyle Hidden -PassThru
    try { Wait-Until 'someone else watches' 30 { Test-Path "$dir\watching.txt" }; & $While } finally { Set-Content "$dir\done.txt" ''; $watching.WaitForExit(30000) | Out-Null }
    $said = Get-Content "$dir\said.txt"
    $said | ForEach-Object { Write-Host "  $_" }
    Check 'they could read what is anyone''s' ([int]($said[0] -split '\|')[0] -gt 0)
    Check 'and nothing of the apps'', at any moment' (-not ($said | Select-Object -Skip 1 | Where-Object { $_ -match '^[1-9]\d*\|\d+\|' }))
    foreach ($app in 'sonarr', 'radarr', 'prowlarr') {
        Check "though $app's key was there, and refused" ($said | Where-Object { $_ -match "^0\|[1-9]\d*\|.*\\$app\\config\.xml$" })
    }
}
# Its three, started and long past the moment they'd open their data.
function Wait-Started([string]$Data) {
    Wait-Apps 300
    $script:keys = Get-Keys $Data
    foreach ($app in 'sonarr', 'radarr', 'prowlarr') { Wait-Until "$app answers with its key" 120 { try { Invoke-App $app 'system/status' } catch { $false } } }
    Start-Sleep 10
}
# Each of them tried to open its folder, was refused, and runs all the same.
function Assert-NoneRefused([string]$Data) {
    foreach ($app in 'sonarr', 'radarr', 'prowlarr') {
        Write-Host "  ${app}: $((Get-Acl "$Data\$app").Sddl)"
        Select-String -Path "$Data\$app\logs\*.txt", "$Data\$app\relayarr-run.log" -Pattern 'denied|unauthorized|permission' -ErrorAction SilentlyContinue | Select-Object -Last 4 | ForEach-Object { Write-Host "  $($_.Filename): $($_.Line)" }
        Check "$app was refused, and says so itself" (Select-String -Path "$Data\$app\logs\$app*.txt" -Pattern "Couldn't set app folder permission|Couldn't set permission" -Quiet)
        $may = (Get-Acl "$Data\$app").Access | ForEach-Object { $_.IdentityReference.Translate([Security.Principal.SecurityIdentifier]).Value } | Sort-Object -Unique
        Check "$app's data is mine, as no more than that, and the PC's own" ("$may" -eq "$(@($sid, 'S-1-3-4', 'S-1-5-18', 'S-1-5-32-544') | Sort-Object)")
    }
}

# Apps of their own, by their settings: where each keeps them on Windows, and the address the SABnzbd that's running writes in
# the registry, which another one starting would hand over to.
function Add-TheirApps {
    foreach ($one in 'Sonarr', 'Radarr', 'Prowlarr') {
        New-Item -ItemType Directory -Force "$env:ProgramData\$one" | Out-Null
        Set-Content "$env:ProgramData\$one\config.xml" "<Config><Port>$(18000 + $one.Length)</Port><ApiKey>made-up-$one</ApiKey></Config>"
        Set-Content "$env:ProgramData\$one\$($one.ToLower()).db" 'theirs'
    }
    New-Item -ItemType Directory -Force "$env:LOCALAPPDATA\sabnzbd\admin" | Out-Null
    Set-Content "$env:LOCALAPPDATA\sabnzbd\sabnzbd.ini" "[misc]`napi_key = madeup`nport = 18080"
    Set-Content "$env:LOCALAPPDATA\sabnzbd\admin\history1.db" 'theirs'
    New-Item -Force 'HKCU:\Software\SABnzbd\api' | Out-Null
    Set-ItemProperty 'HKCU:\Software\SABnzbd\api' url 'http://127.0.0.1:18080/sabnzbd/api?apikey=madeup'
    # Theirs runs, and says it's SABnzbd to whoever asks.
    $script:theirSab = Start-Job {
        $listener = New-Object Net.HttpListener
        $listener.Prefixes.Add('http://127.0.0.1:18080/')
        $listener.Start()
        while ($true) { $asked = $listener.GetContext(); $body = (New-Object IO.StreamReader $asked.Request.InputStream).ReadToEnd(); Add-Content "$env:TEMP\their-sabnzbd.log" "$(Get-Date -Format HH:mm:ss) $($asked.Request.HttpMethod) $($asked.Request.RawUrl) $body ($($asked.Request.UserAgent))"; $bytes = [Text.Encoding]::UTF8.GetBytes('5.1.3'); $asked.Response.ContentType = 'text/plain'; $asked.Response.OutputStream.Write($bytes, 0, $bytes.Length); $asked.Response.Close() }
    }
    Wait-Until 'their SABnzbd answers' 30 { try { (Invoke-WebRequest -UseBasicParsing 'http://127.0.0.1:18080/made-sure' -TimeoutSec 3).Content -eq '5.1.3' } catch { $false } }
    $script:theirs = Get-Theirs
    $script:askedBefore = 0
}
function Get-Theirs {
    $files = Get-ChildItem -Recurse -Force "$env:ProgramData\Sonarr", "$env:ProgramData\Radarr", "$env:ProgramData\Prowlarr", "$env:LOCALAPPDATA\sabnzbd"
    $files | ForEach-Object { "$($_.FullName) $(if (-not $_.PSIsContainer) { $_.LastWriteTimeUtc.Ticks }) $((Get-Acl $_.FullName).Sddl) $(if (-not $_.PSIsContainer) { (Get-FileHash $_.FullName).Hash })" }
    "registry $((Get-ItemProperty 'HKCU:\Software\SABnzbd\api').url)"
}
function Assert-TheirsUntouched {
    $now = Get-Theirs
    $changed = Compare-Object $theirs $now
    $changed | ForEach-Object { Write-Host "$($_.SideIndicator) $($_.InputObject)" }
    Check 'their own apps'' settings are as they were' (-not $changed)
    # Until it's set up, Relayarr reads the history of the one Setup found, as its page offers that one. Never more than read,
    # and nothing once it runs its own.
    $asked = @(Get-Content "$env:TEMP\their-sabnzbd.log" | Where-Object { $_ -match ' /api' })
    $asked | Select-Object -Skip $script:askedBefore | ForEach-Object { Write-Host "  their SABnzbd was asked $_" }
    Check 'and their SABnzbd was only ever read' (-not ($asked -notmatch 'POST /api mode=(history|queue)&'))
    Check 'and not since Relayarr runs its own' ($asked.Count -eq $script:askedBefore)
}

# The library ----------------------------------------------------------------------------------------------------------

# A service of Couchdog's name and account, as an older Couchdog is, which does what it's told to files.
function Add-CouchdogService {
    sc.exe create Couchdog binPath= "$env:SystemRoot\System32\cmd.exe /c exit" start= demand | Out-Null
    sc.exe config Couchdog obj= 'NT SERVICE\Couchdog' | Out-Null
    if ($LASTEXITCODE) { throw 'FAILED: a service to stand in for Couchdog' }
}
# The folder movies, shows and downloads all go in, as Setup offers them (and an older one had it).
function Get-Library([string]$Data) {
    $set = @(Get-Content "$Data\relayarr.env")
    $set -match '^RELAYARR_MEDIA=' | ForEach-Object { $_ -replace '^[^=]+=', '' }
    $set -match '^RELAYARR_MOVIES_FOLDER=' | ForEach-Object { Split-Path ($_ -replace '^[^=]+=', '') }
}
# What an account can do with FILE and its folder: read it, change it, add one beside it, take that away. By a service run as it.
function Test-AsService([string]$Service, [string]$File) {
    $dir = 'C:\probe'; New-Item -ItemType Directory -Force $dir | Out-Null
    icacls $dir /grant '*S-1-1-0:(OI)(CI)M' | Out-Null
    Remove-Item "$dir\*.txt"
    Set-Content "$dir\file.txt" $File
    if (-not (Test-Path "$dir\probe.exe")) {
        Add-Type -OutputAssembly "$dir\probe.exe" -OutputType ConsoleApplication -ReferencedAssemblies System.ServiceProcess -TypeDefinition @'
using System;
using System.IO;
class Probe : System.ServiceProcess.ServiceBase
{
    static void Main() { Run(new Probe()); }
    static void Try(string what, Action action, ref string can) { try { action(); can = (can + " " + what).Trim(); } catch (Exception e) { File.AppendAllText(@"C:\probe\why.txt", what + ": " + e.Message + "\r\n"); } }
    protected override void OnStart(string[] args)
    {
        string can = "", file = File.ReadAllText(@"C:\probe\file.txt").Trim(), other = Path.Combine(Path.GetDirectoryName(file), "probe.txt");
        Try("read", () => File.ReadAllText(file), ref can);
        Try("change", () => File.AppendAllText(file, "more"), ref can);
        Try("add", () => File.WriteAllText(other, "new"), ref can);
        if (can.EndsWith("add")) Try("delete", () => File.Delete(other), ref can);
        File.WriteAllText(@"C:\probe\said.txt", can);
    }
}
'@
    }
    $was = (Get-ItemProperty "HKLM:\SYSTEM\CurrentControlSet\Services\$Service").ImagePath
    sc.exe config $Service binPath= "$dir\probe.exe" | Out-Null
    sc.exe start $Service | Out-String | Write-Host
    for ($i = 0; $i -lt 60 -and -not (Test-Path "$dir\said.txt"); $i++) { Start-Sleep -Milliseconds 500 }
    # It may say it's starting for long after, and can't be stopped until then: what it was for is done.
    Get-Process probe -ErrorAction SilentlyContinue | Stop-Process -Force
    Wait-Until "the service that tried it has stopped" 60 { (Get-Service $Service).Status -eq 'Stopped' }
    Set-ItemProperty "HKLM:\SYSTEM\CurrentControlSet\Services\$Service" ImagePath $was
    Get-Content "$dir\why.txt" -ErrorAction SilentlyContinue | ForEach-Object { Write-Host "  $_" }
    if (-not (Test-Path "$dir\said.txt")) { sc.exe qc $Service | Write-Host; Get-WinEvent -LogName System -MaxEvents 8 | Format-List TimeCreated, Message | Out-String | Write-Host; throw "FAILED: $Service tries $File" }
    $can = "$(Get-Content "$dir\said.txt")"
    Write-Host "  $Service can with ${File}: $can"
    $can
}
# As me, with no administrator's rights: this PC's user has them always, which would let it at anything. So by a person who's
# in Users alone, and has mine where it's named.
function Test-Rights([string]$File, [string]$Who) {
    $rules = (Get-Acl -LiteralPath $File).Access | Where-Object { $_.AccessControlType -eq 'Allow' -and $_.IdentityReference.Translate([Security.Principal.SecurityIdentifier]).Value -eq $Who }
    [bool]($rules | Where-Object { ($_.FileSystemRights -band [Security.AccessControl.FileSystemRights]::Modify) -eq [Security.AccessControl.FileSystemRights]::Modify })
}
$everything = 'read change add delete'

# WM_QUERYENDSESSION and WM_ENDSESSION to every window of a process, as Windows sends them; how long they took, in ms.
Add-Type @'
using System; using System.Runtime.InteropServices;
public static class SignOut {
    delegate bool Each(IntPtr window, IntPtr x);
    [DllImport("user32.dll")] static extern bool EnumWindows(Each each, IntPtr x);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr window, out uint process);
    [DllImport("user32.dll")] static extern IntPtr SendMessage(IntPtr window, uint message, IntPtr w, IntPtr l);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern bool ShutdownBlockReasonQuery(IntPtr window, System.Text.StringBuilder reason, ref uint length);
    public static long Of(int id) {
        var watch = System.Diagnostics.Stopwatch.StartNew();
        bool said = false;
        EnumWindows((window, x) => {
            uint process; GetWindowThreadProcessId(window, out process);
            if (process != id || SendMessage(window, 0x11, IntPtr.Zero, IntPtr.Zero) == IntPtr.Zero) return true;
            uint length = 256; var reason = new System.Text.StringBuilder(256);
            if (ShutdownBlockReasonQuery(window, reason, ref length)) { said = true; Console.WriteLine("It says: " + reason); }
            SendMessage(window, 0x16, new IntPtr(1), IntPtr.Zero);
            return true;
        }, IntPtr.Zero);
        return said ? watch.ElapsedMilliseconds : -1;
    }
}
'@

Check 'no Relayarr is here yet' (-not (Test-Path $program) -and -not (Test-Path $data) -and -not (Test-Path $oldProgram) -and -not (Test-Path $oldData))
try {
    switch ($Scenario) {
        'fresh' {
            # Set for their own work, and not for Relayarr.
            [Environment]::SetEnvironmentVariable('RELAYARR_PORT', '3000', 'User')
            # Someone else of this PC has its tasks' names first.
            $alexs = Add-Alex
            foreach ($one in "Relayarr-$sid", "Relayarr-Update-$sid") {
                Check "someone else can take $one" ((Invoke-AsAlex "$env:SystemRoot\System32\schtasks.exe" "/create /tn $one /tr notepad.exe /sc once /st 00:00 /f") -eq 0)
                Write-Host (Get-Access $one)
            }
            Check 'Setup installs' ((Invoke-Exe $Setup $silent) -eq 0)
            Assert-RunsAsMe
            foreach ($one in "Relayarr-$sid", "Relayarr-Update-$sid") {
                Write-Host (Get-Access $one)
                Check "$one is its own" ((Get-ScheduledTask $one).Actions[0].Execute -notmatch 'notepad' -and (Get-Access $one) -notmatch $alexs)
            }
            # And where it can't be taken back, as by someone who is no administrator, that's said.
            $copy = "$env:SystemDrive\alexs"
            New-Item -ItemType Directory $copy | Out-Null
            icacls $copy /grant 'alex:(OI)(CI)M' | Out-Null
            Copy-Item $starter, "$program\Relayarr.xml" $copy
            Check 'someone else registers their own' ((Invoke-AsAlex "$copy\Relayarr.exe" "register $copy\task.txt") -eq 0)
            Check 'and again, over them' ((Invoke-AsAlex "$copy\Relayarr.exe" "register $copy\task.txt") -eq 0)
            Check 'and takes them away' ((Invoke-AsAlex "$copy\Relayarr.exe" 'unregister') -eq 0 -and -not (Test-Task "Relayarr-$alexs"))
            & "$env:SystemRoot\System32\schtasks.exe" /create /tn "Relayarr-$alexs" /tr notepad.exe /sc once /st 00:00 /f | Out-Null
            Check 'but is refused where the name is taken' ((Invoke-AsAlex "$copy\Relayarr.exe" "register $copy\task.txt") -eq 1)
            Check 'and told which' ((Get-Content "$copy\task.txt") -eq "Relayarr-$alexs")
            # Setup, as them: says so, and takes itself away again without the task it may not touch.
            Copy-Item $Setup "$copy\Setup.exe"
            # With a library folder of their own, as the first one's is that person's to change.
            $theirData = "$env:SystemDrive\Users\alex\AppData\Local\Relayarr"
            New-Item -ItemType Directory "$copy\Media", $theirData | Out-Null
            Set-Content "$theirData\relayarr.env" "RELAYARR_MEDIA=$copy\Media"
            Check 'their Setup fails' ((Invoke-AsAlex "$copy\Setup.exe" "$($silent -join ' ') /LOG=$copy\setup.log" 300) -eq 1)
            Check 'for that task' ((Get-Content "$copy\setup.log" -Raw) -match "Windows refused the task Relayarr-$alexs")
            $theirProgram = "$env:SystemDrive\Users\alex\AppData\Local\Programs\Relayarr"
            Check 'though it is there' (Test-Path "$theirProgram\Relayarr.exe")
            Invoke-AsAlex "$theirProgram\unins000.exe" ($silent -join ' ') 120 | Out-Null
            Wait-Until 'and it uninstalls' 60 { -not (Test-Path $theirProgram) }
            Check 'but the task it may not touch' (Test-Task "Relayarr-$alexs")
            Unregister-ScheduledTask "Relayarr-$alexs" -Confirm:$false
            Check 'nothing outside the profile' (-not (Test-Path $oldProgram) -and -not (Test-Path $oldData))
            Assert-StartMenu
            $library = Get-Library $data
            icacls $library | Out-String | Write-Host
            Check 'its library folder is for me to change, and others here to read' ((icacls $library | Out-String) -match 'Users:\(OI\)\(CI\)\(RX\)' -and -not ((icacls $library | Out-String) -match '\(I\)'))
            Set-Content "$library\mine.txt" 'mine'
            Check 'Windows lets other devices in once asked' ((Invoke-Exe $starter 'allow', '0') -eq 0)
            Check 'by a rule for its own Java' (Get-NetFirewallApplicationFilter -Program "$program\runtime\bin\java.exe")

            # It comes back: at once when the program ends, and by its task when the starter itself is ended.
            $before = Get-Java $program
            $before | ForEach-Object { Stop-Process -Id $_.ProcessId -Force }
            Wait-Until 'it is back after a crash' 90 { (Test-Answers) -and -not (Get-Java $program | Where-Object { $_.ProcessId -in $before.ProcessId }) }
            Get-Starter | Stop-Process -Force
            Wait-Until 'its server stops with the starter' 60 { -not (Get-Java $program) }
            $again = (Get-ScheduledTask "Relayarr-$sid").Triggers | Where-Object { $_.Repetition.Interval -eq 'PT5M' }
            Check 'its task looks every five minutes' $again
            Start-ScheduledTask "Relayarr-$sid"
            Wait-Until 'and starts it again' 120 { Test-Answers }

            # What Windows sends its windows at a sign-out: it says why it needs a moment, and is done once the server is.
            $starting = Get-Starter
            $took = [SignOut]::Of($starting.Id)
            Write-Host "stopped for a sign-out in $took ms"
            Check 'a sign-out waits for the server to stop' ($took -gt 0 -and -not (Get-Java $program))
            Check 'which stops by itself' ((Get-Content "$data\logs\relayarr.log" -Tail 1) -match '\[starter\] Stopped')
            $starting.WaitForExit()

            # Someone else's has the port: the Start menu doesn't open theirs as if it were this one.
            $other = Start-Job -ArgumentList $port {
                param($port)
                $web = New-Object Net.HttpListener
                $web.Prefixes.Add("http://127.0.0.1:$port/")
                $web.Start()
                while ($true) {
                    $asked = $web.GetContext()
                    if ($asked.Request.Url.AbsolutePath -eq '/done') { $asked.Response.Close(); return }
                    $says = [Text.Encoding]::UTF8.GetBytes('{"versionCode":1}')
                    $asked.Response.ContentType = 'application/json'
                    $asked.Response.OutputStream.Write($says, 0, $says.Length)
                    $asked.Response.Close()
                }
            }
            Wait-Until "someone else's answers" 60 { Test-Answers }
            $said = Get-Said 'open'
            Write-Host $said
            Check "the Start menu says it's someone else's" ($said -match "(?s)already running on this PC for someone else.*have them uninstall theirs first")
            try { Invoke-WebRequest -UseBasicParsing "http://127.0.0.1:$port/done" -TimeoutSec 5 | Out-Null } catch { }
            Wait-Job $other -Timeout 30 | Remove-Job

            # Theirs is over the PC's in what Windows gives a program, and not here.
            [Environment]::SetEnvironmentVariable('RELAYARR_PORT', '8789', 'Machine')
            Set-Content "$data\kept.txt" 'kept'
            # A library folder they set by hand, written as Relayarr can read it, is the one an update keeps.
            $moved = "$env:SystemDrive\Elsewhere"
            New-Item -ItemType Directory $moved | Out-Null
            $line = "RELAYARR_MOVIES_FOLDER = `"$moved`""
            (Get-Content "$data\relayarr.env") -replace '^RELAYARR_MOVIES_FOLDER=.*', $line | Set-Content "$data\relayarr.env"
            Check 'Setup runs over it' ((Invoke-Exe $Setup $silent) -eq 0)
            Check 'and keeps the folder they set, as they wrote it' ((Get-Content "$data\relayarr.env") -contains $line)
            Check 'and one whose drive is away doesn''t stop it' ($(
                (Get-Content "$data\relayarr.env") -replace '^RELAYARR_TV_FOLDER=.*', 'RELAYARR_TV_FOLDER=Q:\TV' | Set-Content "$data\relayarr.env"
                (Invoke-Exe $Setup $silent) -eq 0 -and (Get-Content "$data\relayarr.env") -contains 'RELAYARR_TV_FOLDER=Q:\TV'))
            Assert-RunsAsMe
            Check 'its data is kept' (Test-Path "$data\kept.txt")
            Check 'it stops when asked to' ((Get-Content "$data\logs\relayarr.log" -Raw) -match '\[starter\] Stopped')
            Get-Content "$data\logs\relayarr.log" -Tail 40

            # Stopped from its icon, as what that leaves: another starter, its task and an update all leave it stopped, until
            # they ask for it.
            Check 'it stops again' ((Invoke-Exe $starter 'stop') -eq 0)
            New-Item 'HKCU:\Software\Relayarr-Stopped' | Out-Null
            Remove-Item "$program\logs\update.log" -ErrorAction SilentlyContinue
            Start-ScheduledTask "Relayarr-$sid"
            Wait-Until 'its starter is there' 30 { Get-Starter }
            Start-ScheduledTask "Relayarr-Update-$sid"
            Wait-Until 'an update leaves it' 60 { (Get-Content "$program\logs\update.log" -Raw -ErrorAction SilentlyContinue) -match "It's stopped, so it isn't installed again now" }
            Check 'and it stays stopped' (-not (Get-Java $program) -and (Get-Starter))
            Check 'the Start menu starts it' ((Invoke-Exe $starter 'start') -eq 0)
            Wait-Until 'and it answers' 120 { Test-Answers }
            Check 'and is no longer stopped' (-not (Test-Path 'HKCU:\Software\Relayarr-Stopped'))
            Assert-RunsAsMe

            # And by its own update, from an older one as far as Windows knows.
            $before = Get-Java $program
            Set-ItemProperty ($oldKey -replace 'HKLM', 'HKCU') DisplayVersion '0.1.1'
            Update-Itself $program '\' "Relayarr-Update-$sid"
            Check 'it updated itself' ((Get-Content "$program\logs\update.log" -Raw) -match "Relayarr $version is installed")
            Assert-RunsAsMe
            Check 'and started again' (-not (Get-Java $program | Where-Object { $_.ProcessId -in $before.ProcessId }))
            Check 'its data is still kept' (Test-Path "$data\kept.txt")

            # One that was cut off, its files half in place, is put right as it next starts, and again if that can't be yet.
            Update-Itself $program -With {
                Invoke-Exe $starter 'stop' | Out-Null
                Set-Content "$program\installing" ''
                Remove-Item -Recurse -Force "$program\runtime"
                Set-Content "$site\down" ''
                Start-ScheduledTask "Relayarr-$sid"
                Wait-Until 'it installs itself again after a cut' 300 { -not (Test-Path "$program\installing") -and (Test-Answers) }
                Check 'though it could not be downloaded at first' (-not (Test-Path "$site\down"))
                Wait-Until 'and that ends' 60 { (Get-ScheduledTask "Relayarr-Update-$sid").State -eq 'Ready' }
            }
            Assert-RunsAsMe

            Invoke-Exe "$program\unins000.exe" $silent | Out-Null
            Check 'its library stays' (Test-Path "$library\mine.txt")
            Wait-Until 'it uninstalls' 60 { -not (Test-Path $program) }
            Check 'with its tasks' ((Get-Mine) -eq 0)
            Check 'and nothing of it runs' (-not (Test-Answers) -and -not (Get-Java $program))
            Check 'but its data stays' (Test-Path "$data\kept.txt")
        }
        'moved' {
            Install-Old
            Add-Theirs
            Check 'Setup moves it' ((Invoke-Exe $Setup $silent) -eq 0)
            Assert-Moved
            Check 'theirs from before is set aside' ((Get-Content "$data.before-*\theirs.txt") -eq 'theirs')
        }
        'by-itself' {
            Install-Old
            Check 'it says it worked' ((Invoke-SetupAsSystem) -eq 0)
            Assert-Moved
        }
        'not-theirs' {
            Install-Old
            Set-ItemProperty $oldKey 'Inno Setup: User' 'someone-else'
            Check "it says it didn't, and what to do" ((Invoke-SetupAsSystem) -ne 0 -and (Get-Content $systemLog -Raw) -match 'sign in to this PC as the person who installed it')
            Assert-StillTheService
        }
        'linked' {
            Install-Old
            New-Item -ItemType Junction "$oldData\link" -Target "$env:SystemRoot\System32\drivers\etc" | Out-Null
            $before = (Get-Java $oldProgram).ProcessId
            Check "Setup says it didn't" ((Invoke-Exe $Setup $silent) -ne 0)
            Check 'the service was never stopped' ("$((Get-Java $oldProgram).ProcessId)" -eq "$before")
            Check 'it says which folder' ((Get-Content "$oldProgram\logs\move.log" -Raw) -match 'Relayarr\\link is a link')
            Assert-StillTheService
        }
        'port' {
            Install-Old
            Stop-Service Relayarr
            Add-Content "$oldData\relayarr.env" 'RELAYARR_PORT = "8090"' # as Relayarr reads it too
            $other = New-Object Net.Sockets.TcpListener ([Net.IPAddress]::Any), 8789
            $other.Start()
            $script:port = 8090
            Start-Service Relayarr
            Wait-Until 'the service answers there' 120 { Test-Answers }
            Check 'Setup moves it' ((Invoke-Exe $Setup $silent) -eq 0)
            Assert-Moved
        }
        'ports-new' {
            Test-EachPort {
                if (Test-Path "$program\unins000.exe") { Invoke-Exe "$program\unins000.exe" $silent | Out-Null }
                Wait-Until 'there is no Relayarr' 60 { -not (Test-Path $program) -and -not (Test-Answers) }
                if (Test-Path $data) { Remove-Item -Recurse -Force $data }
            }
        }
        'ports-update' {
            Check 'Setup installs' ((Invoke-Exe $Setup $silent) -eq 0)
            Assert-RunsAsMe
            Test-EachPort { Check 'the one there stops' ((Invoke-Exe $starter 'stop') -eq 0) }

            Write-Host '--- and as it starts by itself'
            Check 'it stops' ((Invoke-Exe $starter 'stop') -eq 0)
            $other = Start-Other 8790
            $said = @(Get-Content "$data\logs\relayarr.log").Count
            Start-ScheduledTask "Relayarr-$sid"
            Wait-Until 'it ends, and says which port' 60 { (Get-Content "$data\logs\relayarr.log" | Select-Object -Skip $said) -match 'Relayarr can''t start\. Port 8790 can''t be opened' }
            Check 'the Start menu says so too' ((Get-Said 'open') -match 'Example Program \(other\.exe\) is using port 8790')
            Stop-Process $other.Id
            Wait-Until 'and it starts once that is closed, with nobody doing anything' 120 { Test-Answers }
            Get-Content "$data\logs\relayarr.log" -Tail 60

            Write-Host '--- and as it listens on this PC alone, beside a program on the network''s address'
            Check 'it stops' ((Invoke-Exe $starter 'stop') -eq 0)
            Add-Content "$data\relayarr.env" "`nRELAYARR_HOST=127.0.0.1"
            $network = (Get-NetIPAddress -AddressFamily IPv4 | Where-Object { $_.IPAddress -notlike '127.*' -and $_.AddressState -eq 'Preferred' } | Select-Object -First 1).IPAddress
            $other = Start-Other 8789, 8790 $network
            Assert-Ends 0
            Assert-RunsAsMe
            Stop-Process $other.Id
        }
        'service-held' {
            Install-Old
            Add-Type -AssemblyName System.ServiceProcess
            $open = New-Object ServiceProcess.ServiceController 'Relayarr'
            $handle = $open.ServiceHandle # as Services has it
            Check 'Setup moves it' ((Invoke-Exe $Setup $silent) -eq 0)
            Wait-Until 'the move is over' 180 { -not (Test-Path $moveKey) -and -not (Test-Task 'Relayarr-Move') }
            Check 'with the service listed still' (Test-Path 'HKLM:\SYSTEM\CurrentControlSet\Services\Relayarr')
            Set-Content "$data\since.txt" 'since'
            Check 'it stops' ((Invoke-Exe $starter 'stop') -eq 0)
            Start-ScheduledTask "Relayarr-$sid"
            Wait-Until 'and starts again' 120 { Test-Answers }
            Check 'Setup runs over it' ((Invoke-Exe $Setup $silent) -eq 0)
            Check 'and moves nothing again' ((Test-Path "$data\since.txt") -and -not (Test-Path "$data.before-*"))
            $handle.Dispose()
            $open.Close()
            Assert-Moved
        }
        'orphaned' {
            Install-Old
            # Someone has a task of that name already, turned off.
            Register-ScheduledTask 'Relayarr-Move' -Action (New-ScheduledTaskAction -Execute 'cmd.exe' -Argument '/c exit') -Settings (New-ScheduledTaskSettingsSet -Disable) | Out-Null
            New-Item -Force $cutKey | Out-Null
            Set-ItemProperty $cutKey CutAt 'started'
            Set-ItemProperty $cutKey Hold 1
            $running = Start-Process $Setup -ArgumentList $silent -PassThru
            $null = $running.Handle
            Wait-Until 'the move waits' 180 { (Get-ItemProperty $cutKey).PSObject.Properties['WasCutAt'] }
            $scheduler = New-Object -ComObject Schedule.Service
            $scheduler.Connect()
            $task = $scheduler.GetFolder('\').GetTask('Relayarr-Move')
            $access = $task.GetSecurityDescriptor(4)
            Write-Host "its task: $($task.Definition.Actions.Item(1).Path), $access"
            Check "its task is the move's own, for SYSTEM and administrators alone" ($task.Enabled -and $task.Definition.Actions.Item(1).Path -like "$oldProgram\move-*" -and $access -match '^D:\w*(\(A;\w*;\w+;;;(SY|BA)\))+$')
            $waiting = Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -match '/MOVE=|Relayarr\.exe"? +begin ' }
            Check 'what Setup waits for is ended' $waiting
            $waiting | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
            Wait-Until 'Setup gives up' 60 { Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -match ' give-up' } }
            Start-Sleep 2
            Check 'and takes nothing away while the move is made' (Test-Path "$program\unins000.exe")
            Remove-ItemProperty $cutKey Hold
            Check 'it ends' ($running.WaitForExit(300000))
            Assert-Moved
        }
        'someone-elses' {
            Install-Old
            # As theirs is left by a cut once its copy was in place, they having signed out.
            New-LocalUser alex -NoPassword | Out-Null
            $theirs = (New-Object Security.Principal.NTAccount 'alex').Translate([Security.Principal.SecurityIdentifier]).Value
            $folder = "$env:SystemDrive\alex"
            foreach ($one in 'Relayarr', 'Relayarr.before-20270101', 'Programs\Relayarr') { New-Item -ItemType Directory "$folder\$one" | Out-Null; Set-Content "$folder\$one\it.txt" $one }
            Copy-Item "$oldProgram\unins000.exe" "$folder\Programs\Relayarr"
            New-Item -Force "$moveKey\Move" | Out-Null
            foreach ($one in @{ Sid = $theirs; LocalAppData = $folder; Installed = 'yes'; Before = "$folder\Relayarr.before-20270101"; Phase = 'trying' }.GetEnumerator()) { Set-ItemProperty "$moveKey\Move" $one.Key $one.Value }
            Check 'Setup moves it for me' ((Invoke-Exe $Setup $silent) -eq 0)
            Wait-Until 'the old program is gone' 180 { -not (Test-Path $oldKey) -and -not (Get-ItemProperty "$moveKey\Move").PSObject.Properties['Phase'] }
            Assert-RunsAsMe
            Check 'its data came along' ((Get-Content "$data\kept\deeper\it.json") -eq 'kept')
            $left = Get-ItemProperty "$moveKey\Move\Left\$theirs"
            Check 'what theirs left is still written down' ($left.Copied -eq 'yes' -and $left.InPlace -eq 'yes' -and $left.Installed -eq 'yes' -and $left.Before -like '*before-20270101')
            Check 'whose is the one now too' ((Get-ItemProperty "$moveKey\Move").MovedTo -eq $sid)
            Check 'for the task to put right once they sign in' (Test-Task 'Relayarr-Move')
            foreach ($one in 'Relayarr', 'Relayarr.before-20270101', 'Programs\Relayarr') { Check "their $one is as it was" ((Get-Content "$folder\$one\it.txt") -eq $one) }
            Start-ScheduledTask 'Relayarr-Move'
            Start-Sleep 5
            Check 'and says so once' (@(Get-Item "$data\logs\move.log", "$oldProgram\logs\move.log" -ErrorAction SilentlyContinue | Select-String 'goes once its owner signs in' | Select-Object -ExpandProperty Line -Unique).Count -eq 1)
        }
        'service-gone' {
            Install-Old
            Add-Theirs
            Invoke-CutOff 'in-place' -Then { Check 'the old one is uninstalled by hand' ((Invoke-Exe "$oldProgram\unins000.exe" $silent) -eq 0); Wait-Until 'and gone' 60 { -not (Get-Service Relayarr -ErrorAction SilentlyContinue) } }
            Wait-Until 'the move is over' 180 { -not (Test-Path $moveKey) -and -not (Test-Task 'Relayarr-Move') }
            Assert-RunsAsMe
            Check 'on the data that was moved' ((Get-Content "$data\kept\deeper\it.json") -eq 'kept')
            Check 'it says why' ((Get-Content "$data\logs\move.log" -Raw) -match 'so this one stays')
            Check 'and what it was moved from is written down as copied' ((Get-ItemProperty "$moveKey-Moved").Data -eq $oldData)
        }
        'uninstalled' {
            Install-Old
            $library = Get-Library $oldData
            Check 'the service is uninstalled by hand' ((Invoke-Exe "$oldProgram\unins000.exe" $silent) -eq 0)
            Wait-Until 'and gone' 60 { -not (Get-Service Relayarr -ErrorAction SilentlyContinue) -and -not (Test-Path $oldProgram) }
            Check 'but its data stays' (Test-Path "$oldData\kept-to-itself.json")

            Write-Host '--- it can''t be brought over'
            New-Item -ItemType Directory 'C:\elsewhere' | Out-Null
            New-Item -ItemType Junction "$oldData\backups-elsewhere" -Target 'C:\elsewhere' | Out-Null
            $log = "$env:TEMP\kept-setup.log"
            Check "Setup says it didn't" ((Invoke-Exe $Setup ($silent + "/LOG=$log")) -ne 0)
            Check 'and where it is' ((Get-Content $log -Raw) -match ([regex]::Escape("What is in $oldData was not brought over: it stays there.")))
            Wait-Until 'nothing is left of the move' 180 { -not (Test-Task 'Relayarr-Move') -and -not (Test-Path $moveKey) -and -not (Test-Path $oldProgram) }
            Assert-RunsAsMe
            Assert-StartMenu
            Check 'it has nothing of theirs' (-not (Test-Path "$data\kept") -and -not (Test-Path "$data\moved-from"))
            Check 'it says why' ((Get-Content "$data\logs\move.log" -Raw) -match 'is a link to somewhere else')
            Check 'what was kept is as it was' ((Get-Content "$oldData\kept\deeper\it.json") -eq 'kept')
            [IO.Directory]::Delete("$oldData\backups-elsewhere")

            Write-Host '--- nor by a Setup run as SYSTEM, which has nobody to ask'
            Check 'which changes nothing' ((Invoke-SetupAsSystem) -eq 0 -and -not (Test-Path "$data\kept") -and (Test-Path "$oldData\kept"))

            Write-Host '--- it can'
            Check 'Setup brings it over' ((Invoke-Exe $Setup $silent) -eq 0)
            Assert-Moved
            Check 'and it says where from' ((Get-Content "$data\moved-from") -eq $oldData)
            Check 'I can change its library' (Test-Rights $library $sid)
            Set-Content "$data\since.txt" 'since'
            Check 'Setup run again' ((Invoke-Exe $Setup $silent) -eq 0)
            Assert-RunsAsMe
            Check 'goes on with that data' ((Test-Path "$data\since.txt") -and @(Get-Item "$data.before-*").Count -eq 1)
            # Theirs taken away, its data too: what was copied is an old copy from then on, not something to bring over again.
            Invoke-Exe "$program\unins000.exe" $silent | Out-Null
            Wait-Until 'it uninstalls' 90 { -not (Test-Path $program) -and -not (Test-Answers) }
            Remove-Item -Recurse -Force $data
            Check 'Setup installs a new one' ((Invoke-Exe $Setup $silent) -eq 0)
            Assert-RunsAsMe
            Check 'which starts with nothing of the old one''s' (-not (Test-Path "$data\kept") -and -not (Test-Path "$data\moved-from"))

            Write-Host '--- the folder is one another account made, and closed'
            Invoke-Exe "$program\unins000.exe" $silent | Out-Null
            Wait-Until 'it uninstalls' 90 { -not (Test-Path $program) -and -not (Test-Answers) }
            Remove-Item -Recurse -Force $data, $oldData
            Add-Alex | Out-Null
            Check 'someone else can make it' ((Invoke-AsAlex "$env:SystemRoot\System32\cmd.exe" "/c mkdir $oldData && mkdir $oldData\theirs && icacls $oldData /inheritance:r /grant:r alex:(OI)(CI)F") -eq 0)
            Check 'Setup installs all the same' ((Invoke-Exe $Setup ($silent + "/LOG=$log")) -eq 0)
            Assert-RunsAsMe
            Check 'and names it' ((Get-Content $log -Raw) -match ([regex]::Escape("$oldData belongs to another account, so it was not used.")))
            Wait-Until 'nothing is left of the move' 400 { -not (Test-Task 'Relayarr-Move') -and -not (Test-Path $moveKey) }
            Check 'with nothing of theirs' (-not (Test-Path "$data\theirs") -and -not (Test-Path "$data\moved-from"))
        }
        'service-broken' {
            Install-Old
            Invoke-CutOff 'in-place' -Then { Set-Service Relayarr -StartupType Disabled }
            Wait-Until 'the move is over' 400 { if (Test-Task 'Relayarr-Move') { Start-ScheduledTask 'Relayarr-Move' -ErrorAction SilentlyContinue }; Start-Sleep 2; -not (Test-Path $moveKey) -and -not (Test-Task 'Relayarr-Move') }
            Assert-Moved
            Check 'it says so once' (@(Select-String "The service doesn't start" "$data\logs\move.log").Count -eq 1)
        }
        'service-dead' {
            Install-Old
            # It runs as someone whose password has changed since: until it's stopped.
            New-LocalUser sam -NoPassword | Out-Null
            & sc.exe config Relayarr obj= '.\sam' password= 'not-it' | Write-Host
            Check "Setup says it didn't" ((Invoke-Exe $Setup $silent) -ne 0)
            Check 'nothing was taken away' ((Test-Path "$program\unins000.exe") -and (Test-Path "$oldProgram\unins000.exe") -and (Test-Path "$data\kept") -and (Test-Path "$oldData\kept"))
            Check 'why, for Setup' ((Get-ItemProperty "$moveKey-Now").Result -eq '6')
            Check 'the new one starts as I sign in' (Get-ScheduledTask "Relayarr-$sid").Settings.Enabled
            Wait-Until 'and may run' 60 { Start-ScheduledTask "Relayarr-$sid"; Start-Sleep 2; Get-Starter }
            Start-ScheduledTask 'Relayarr-Move'
            Wait-Until 'it is looked at again' 60 { (Get-ScheduledTask 'Relayarr-Move').State -eq 'Ready' }
            Check 'which takes nothing away either' ((Test-Path "$program\unins000.exe") -and (Get-Service Relayarr))
            Check 'it says so once' (@(Select-String "The service doesn't start" "$oldProgram\logs\move.log").Count -eq 1)
            # Used since, with nobody watching (a server takes the mark as it starts), then tried again and not starting.
            Remove-Item "$data\moved-to-sign-in"
            Set-Content "$data\since.txt" 'since'
            Check "Setup says it didn't, again" ((Invoke-Exe $Setup $silent) -ne 0)
            Check 'on the same copy' (Test-Path "$data\since.txt")
            & sc.exe config Relayarr obj= 'NT SERVICE\Relayarr' | Write-Host
            Start-Service Relayarr
            Wait-Until 'the service answers again' 180 { Test-Answers }
            Start-ScheduledTask 'Relayarr-Move'
            Assert-StillTheService
            Check 'the copy that was used is set aside' ((Get-Content "$data.tried-*\since.txt") -eq 'since')
        }
        'stuck-again' {
            Install-Old
            New-LocalUser sam -NoPassword | Out-Null
            & sc.exe config Relayarr obj= '.\sam' password= 'not-it' | Write-Host
            Check "Setup says it didn't" ((Invoke-Exe $Setup $silent) -ne 0)
            Check 'neither runs, and both stay' ((Get-ItemProperty "$moveKey\Move").Phase -eq 'stuck' -and (Test-Path "$oldProgram\unins000.exe"))
            Set-Content "$data\since.txt" 'since'
            $works = (Resolve-Path -LiteralPath (Join-Path $Setups "Relayarr-Setup-$Version.exe")).Path
            Check 'Setup again moves it' ((Invoke-Exe $works $silent) -eq 0)
            Assert-Moved
            Check 'on the data that was moved, not a new copy' (Test-Path "$data\since.txt")
            Check 'and sets none aside' (-not (Test-Path "$data.*"))
        }
        'cut-again' {
            Install-Old
            Add-Theirs
            # Something has a file of the copy open, so a new move can't put the last one right first: theirs still comes back.
            Invoke-CutOff 'copied' -Then {
                $open = [IO.File]::Open("$data.moving\kept\deeper\it.json", 'Open', 'Read', 'None')
                Check "Setup says it didn't" ((Invoke-Exe $Setup $silent) -ne 0)
                $open.Close()
            }
            Assert-StillTheService
            Invoke-CutOff 'copied' -Then { Check 'Setup moves it all the same' ((Invoke-Exe $Setup $silent) -eq 0) }
            Assert-Moved
            Check 'theirs from before is set aside' ((Get-Content "$data.before-*\theirs.txt") -eq 'theirs')
        }
        'not-moved' {
            Install-Old
            Add-Theirs
            # As after an earlier move, and the service installed again since.
            New-Item -Force "$moveKey-Moved" | Out-Null
            Set-ItemProperty "$moveKey-Moved" Data $oldData
            Check "Setup says it didn't" ((Invoke-Exe $Setup $silent) -ne 0)
            Assert-StillTheService
            Check 'its data is no old copy, as it runs on it' (-not (Test-Path "$moveKey-Moved"))
            Check 'a copy no server started on is not kept' (-not (Test-Path "$data.tried-*"))
        }
        'not-moved-by-itself' {
            Install-Old
            Check "it says it didn't, and why" ((Invoke-SetupAsSystem) -ne 0 -and (Get-Content $systemLog -Raw) -match "didn't start as")
            Assert-StillTheService
        }
        { $_ -in 'cut-before', 'cut-trying' } {
            Install-Old
            Add-Theirs
            foreach ($step in $(if ($Scenario -eq 'cut-before') { 'asked', 'stopping', 'stopped', 'set-aside', 'copying' } else { 'copied', 'in-place', 'started', 'answered' })) {
                Invoke-CutOff $step
                Assert-StillTheService
            }
            if ($Scenario -eq 'cut-trying') {
                $kept = @(Get-Item "$data.tried-*")
                Check 'the copy it answered on is set aside' ($kept -and (Get-Content "$($kept[-1])\kept\deeper\it.json") -eq 'kept')
                Check 'and it says where' ((Get-Content "$oldProgram\logs\move.log" -Raw).Contains($kept[-1].FullName))
            }
            if ($Scenario -eq 'cut-trying') { Invoke-CutOff 'copied' -Alone; Assert-StillTheService }
            Remove-Item -Recurse $cutKey
            Set-Service Relayarr -StartupType Manual # started by hand is a service still, not one that has moved
            Check 'Setup moves it after all that' ((Invoke-Exe $Setup $silent) -eq 0)
            Assert-Moved
        }
        'cut-undo' {
            Install-Old
            Add-Theirs
            foreach ($step in 'undoing', 'undone', 'put-back') {
                Invoke-CutOff $step
                Assert-StillTheService
            }
            Invoke-CutOff 'undoing' -Alone
            Assert-StillTheService
        }
        { $_ -in 'cut-after', 'cut-leaving' } {
            Install-Old
            $steps = if ($Scenario -eq 'cut-after') { 'moved', 'disabled' } else { 'uninstalled', 'forgotten' }
            Invoke-CutOff $steps[0]
            Assert-Moved
            Reset-Old
            Invoke-CutOff $steps[1]
            Assert-Moved
            if ($Scenario -eq 'cut-after') { Reset-Old; Invoke-CutOff 'moved' -Alone; Assert-Moved }
        }
        'apps' {
            Add-TheirApps
            Check 'Setup installs' ((Invoke-Exe $Setup $silent) -eq 0)
            Assert-RunsAsMe
            Check 'it found theirs, to offer' ((Get-Content "$data\relayarr.env") -match '^SABNZBD_API_KEY=madeup')
            Add-Alex | Out-Null
            Watch-Keys $data { Set-Up $data }
            Assert-NoneRefused $data
            Assert-AppsRunAsMe
            Assert-TheirsUntouched
            # What SABnzbd needs to keep working once it restarts itself, as its settings page has it do.
            $before = (Get-Apps $data | Where-Object { $_.CommandLine -match 'sabnzbd' }).ProcessId
            Invoke-Sab 'restart' | Out-Null
            Wait-Until 'SABnzbd restarts' 120 { try { (Invoke-Sab 'version').version -and "$((Get-Apps $data | Where-Object { $_.CommandLine -match 'sabnzbd' }).ProcessId)" -ne "$before" } catch { $false } }
            Assert-TheirsUntouched
            Check 'it stops' ((Invoke-Exe $starter 'stop') -eq 0)
            Wait-Until 'and its apps with it' 30 { -not (Get-Apps $data) }
            Assert-TheirsUntouched
            Watch-Keys $data {
                Start-ScheduledTask "Relayarr-$sid"
                Wait-Until 'it starts again' 120 { Test-Answers }
                Wait-Started $data
            }
            Get-Starter | Stop-Process -Force
            Wait-Until 'and its apps end with the starter, however that ends' 60 { -not (Get-Apps $data) }
            Start-ScheduledTask "Relayarr-$sid"
            Wait-Until 'it starts again' 120 { Test-Answers }
            Wait-Apps 180
            Invoke-Exe "$program\unins000.exe" $silent | Out-Null
            Wait-Until 'it uninstalls' 90 { -not (Test-Path $program) }
            Check 'and no app of its runs on' (-not (Get-Apps $data))
            Check 'their data stays' (Test-Path "$data\sonarr\sonarr.db")
            Assert-TheirsUntouched
        }
        'apps-moved' {
            Add-TheirApps
            Install-Old
            Set-Up $oldData
            Write-Host 'Paired with Couchdog, and with something of each app''s own to keep'
            $code = @(Select-String 'Pairing code: ([0-9-]+)' "$oldData\logs\relayarr.out.log")[-1].Matches[0].Groups[1].Value -replace '-', ''
            $pair = @{ code = $code; couchdog = @{ instance = 'install-test'; address = 'http://127.0.0.1:8787' }; eventsToken = 'x' * 64
                sources = @(@{ key = 'shows'; sourceId = 'install-test-shows' }); space = @{ kind = 'library'; roots = @(Get-Library $oldData) } }
            $token = (Invoke-RestMethod "$page/couchdog/pair" -Method Post -ContentType 'application/json' -Body ($pair | ConvertTo-Json -Depth 5)).token
            Check 'it pairs' $token
            foreach ($app in 'sonarr', 'radarr', 'prowlarr') { Invoke-App $app 'tag' @{ label = 'kept' } | Out-Null }

            Write-Host 'It updates itself to this version, as a service'
            $site = "$env:TEMP\next"; New-Item -ItemType Directory -Force $site | Out-Null
            $code = [int]($Version -split '\.')[-1]
            Copy-Item (Join-Path $Setups "relayarr-$Version.tar.gz") "$site\next.tar.gz"
            # By cmd, as openssl says what it does where an error would go.
            $openssl = "`"$env:ProgramFiles\Git\usr\bin\openssl.exe`""
            foreach ($one in "genrsa -out `"$site\key.pem`" 3072", "rsa -in `"$site\key.pem`" -pubout -out `"$oldProgram\update-key.pem`"", "dgst -sha256 -sign `"$site\key.pem`" -out `"$site\next.sig`" `"$site\next.tar.gz`"") {
                Set-Content "$site\one.cmd" "@$openssl $one 2>&1"
                & cmd.exe /c "$site\one.cmd" | Out-Null
                if ($LASTEXITCODE) { throw "FAILED: openssl $one" }
            }
            @{ versionCode = $code; versionName = $Version; linux = @{ path = '/next.tar.gz'; size = (Get-Item "$site\next.tar.gz").Length
                sha256 = (Get-FileHash "$site\next.tar.gz").Hash.ToLower(); signature = [Convert]::ToBase64String([IO.File]::ReadAllBytes("$site\next.sig"))
                minRuntime = 99; minWindowsRuntime = 1; minMacRuntime = 99 } } | ConvertTo-Json | Set-Content -Encoding ascii "$site\relayarr.json"
            $server = Start-Job -ArgumentList $site {
                param($site)
                $listener = New-Object Net.HttpListener
                $listener.Prefixes.Add('http://127.0.0.1:8783/')
                $listener.Start()
                while ($true) {
                    $asked = $listener.GetContext()
                    try { $bytes = [IO.File]::ReadAllBytes("$site\$($asked.Request.Url.AbsolutePath.Trim('/'))"); $asked.Response.ContentLength64 = $bytes.Length; $asked.Response.OutputStream.Write($bytes, 0, $bytes.Length); $asked.Response.Close() } catch { }
                }
            }
            Add-Content "$oldData\relayarr.env" 'LAUNCHER_RELEASES=http://127.0.0.1:8783/relayarr.json'
            Restart-Service Relayarr
            Wait-Until 'the service answers' 180 { Test-Answers }
            $bearer = @{ Authorization = "Bearer $token" }
            Wait-Until 'it updates itself' 400 {
                try { Invoke-WebRequest -UseBasicParsing "$page/couchdog/v1/update" -Method Post -Headers $bearer -TimeoutSec 20 | Out-Null } catch { }
                Start-Sleep 3
                try { (Invoke-RestMethod "$page/health" -TimeoutSec 3).versionCode -eq $code } catch { $false }
            }
            Check 'still as the service' ((Get-Service Relayarr).Status -eq 'Running')
            Wait-Apps 300
            Invoke-WebRequest -UseBasicParsing "$page/sign-in" -Method Post -Body @{ username = 'admin'; password = 'first password' } -SessionVariable session | Out-Null
            Check 'its page says to run Setup' ((Invoke-WebRequest -UseBasicParsing "$page/" -WebSession $session).Content -match 'Relayarr needs one update by hand.*releases/latest/download/Relayarr-Setup\.exe')
            Assert-TheirsUntouched

            $before = @{}; Get-ChildItem "$oldData\apps" -Directory | ForEach-Object { $before[$_.Name] = $true }
            $sidKeys = $keys | ConvertTo-Json
            Add-Alex | Out-Null
            Watch-Keys $data { Check 'Setup moves it' ((Invoke-Exe $Setup $silent) -eq 0); Wait-Started $data }
            Assert-NoneRefused $data
            Assert-Moved
            Check 'its apps'' keys are the same' ((Get-Keys $data | ConvertTo-Json) -eq $sidKeys)
            Wait-Apps 300
            Assert-AppsRunAsMe
            foreach ($app in 'sonarr', 'radarr', 'prowlarr') { Check "$app has what it had" ((Invoke-App $app 'tag').label -contains 'kept') }
            Check 'their history came along' ((Test-Path "$data\sabnzbd\admin\history1.db") -and (Test-Path "$data\sonarr\sonarr.db"))
            Check 'no app was fetched again' (-not (Get-ChildItem "$data\apps" -Directory | Where-Object { -not $before[$_.Name] }))
            Get-ChildItem -Recurse "$data\launcher" -Depth 2 | ForEach-Object { Write-Host "  $($_.FullName)" }
            Check 'the version it updated itself to came along' (Get-ChildItem -Recurse "$data\launcher" -Filter '*.tar.gz' -ErrorAction SilentlyContinue)
            $library = Get-Library $data
            Check "its library is the same, $library" ((Invoke-App 'sonarr' 'rootfolder').path -like "$library*")
            Check 'Couchdog is paired with it still' ((Invoke-WebRequest -UseBasicParsing "$page/couchdog/v1/update" -Headers $bearer).StatusCode -eq 200)
            Invoke-WebRequest -UseBasicParsing "$page/sign-in" -Method Post -Body @{ username = 'admin'; password = 'first password' } -SessionVariable session | Out-Null
            $shown = (Invoke-WebRequest -UseBasicParsing "$page/" -WebSession $session).Content
            Check 'its page says where the old copy is' ($shown -match 'An old copy of Relayarr' -and $shown -notmatch 'one update by hand')
            Assert-TheirsUntouched
            $server | Remove-Job -Force -ErrorAction SilentlyContinue
        }
        'library' {
            Write-Host '--- Relayarr moves first, Couchdog is a service still'
            Install-Old
            $library = Get-Library $oldData
            New-Item -ItemType Directory "$library\tv\A Show\Season 1" -Force | Out-Null
            $made = "$library\tv\A Show\Season 1\Episode 1.mkv"
            # Made by Relayarr's service, and its own.
            Set-Content $made 'made by the service'
            icacls "$library\tv" /setowner 'NT SERVICE\Relayarr' /T /Q | Out-Null
            Add-CouchdogService
            $couchdog = (New-Object Security.Principal.NTAccount 'NT SERVICE\Couchdog').Translate([Security.Principal.SecurityIdentifier]).Value
            Check 'before, Couchdog''s service only reads it' ((Test-AsService 'Couchdog' $made) -eq 'read')
            Check 'and I can''t change it by any right of my own' (-not (Test-Rights $made $sid))
            Check 'Setup moves it' ((Invoke-Exe $Setup $silent) -eq 0)
            Assert-Moved
            Check 'I can change what the service made' (Test-Rights $made $sid)
            Check 'so can Couchdog''s service' ((Test-AsService 'Couchdog' $made) -eq $everything)
            Set-Content "$library\movies.txt" 'made by me'
            Check 'and what I make' ((Test-AsService 'Couchdog' "$library\movies.txt") -eq $everything)
            Check 'others here still only read it' ((icacls $library | Out-String) -match 'Users:\(OI\)\(CI\)\(RX\)')
            # Couchdog then moves to me too, and its service goes.
            sc.exe delete Couchdog | Out-Null
            Check 'and I can, once Couchdog runs as me as well' ((Test-Rights $made $sid) -and (Test-Rights "$library\movies.txt" $sid))

            Write-Host '--- Couchdog moved first, and runs as me; Relayarr is a service still'
            Remove-Item -Recurse -Force $library
            Reset-Old
            New-Item -ItemType Directory "$library\tv\A Show" -Force | Out-Null
            $made = "$library\tv\A Show\Episode 1.mkv"
            Set-Content $made 'made by the service'
            icacls "$library\tv" /setowner 'NT SERVICE\Relayarr' /T /Q | Out-Null
            Check 'until Relayarr moves, I can read it' ((icacls $made | Out-String) -match 'Users:\(I\)\(RX\)')
            Check 'Setup moves it' ((Invoke-Exe $Setup $silent) -eq 0)
            Assert-Moved
            Check 'then I can change what the service made' (Test-Rights $made $sid)
            Check 'and no service is named that isn''t here' ((icacls $library | Out-String) -notmatch 'Couchdog')

            Write-Host '--- Relayarr installed new, with a folder that is there already, and Couchdog a service'
            Invoke-Exe "$program\unins000.exe" $silent | Out-Null
            Wait-Until 'it uninstalls' 90 { -not (Test-Path $program) }
            Remove-Item -Recurse -Force $library, $data
            Add-CouchdogService
            Check 'Setup makes the folder' ((Invoke-Exe $Setup $silent) -eq 0 -and (Test-Path $library))
            Set-Content "$library\new.txt" 'made by me'
            Check 'which Couchdog''s service can change' ((Test-AsService 'Couchdog' "$library\new.txt") -eq $everything)
            Invoke-Exe "$program\unins000.exe" $silent | Out-Null
            Wait-Until 'it uninstalls' 90 { -not (Test-Path $program) }
            Remove-Item -Recurse -Force $library, $data
            New-Item -ItemType Directory "$library\movies" | Out-Null
            icacls $library /inheritance:r /grant "*${sid}:(OI)(CI)F" '*S-1-5-32-544:(OI)(CI)F' | Out-Null
            Set-Content "$library\movies\found.txt" 'mine'
            Check 'Setup takes the one that is there' ((Invoke-Exe $Setup $silent) -eq 0)
            Check 'which Couchdog''s service can change too' ((Test-AsService 'Couchdog' "$library\movies\found.txt") -eq $everything)
            Check 'and nobody else was let in' ((icacls $library | Out-String) -notmatch 'Users:')
            sc.exe delete Couchdog | Out-Null
        }
    }
} catch {
    # What a failure is read from: nothing of anyone's, on a PC nobody uses.
    if (Test-Path "$moveKey\Move") { Get-ItemProperty "$moveKey\Move" | Out-String | Write-Host }
    foreach ($log in "$data\logs\*.log", "$oldData\logs\*.log", "$data\sabnzbd\relayarr-run.log", "$oldProgram\logs\*.log", "$env:TEMP\Setup Log*.txt", "$env:TEMP\kept-setup.log", "$env:SystemDrive\alexs\setup.log", $systemLog) {
        Get-Item $log -ErrorAction SilentlyContinue | ForEach-Object { Write-Host "--- $_"; Get-Content $_ -Tail 60 }
    }
    Get-CimInstance Win32_Process -Filter "Name='java.exe' OR Name='Relayarr.exe'" | Format-List ProcessId, CommandLine | Out-String | Write-Host
    throw
}
Write-Host "${Scenario}: all checks passed"
