<#
.SYNOPSIS
  Builds Relayarr's installer for Windows: Relayarr-Setup-<version>.exe, with its sha256 beside it.

.DESCRIPTION
  From a built jar and its bundle.info, and the launcher's jar: makes Relayarr's own Java runtime with jlink (exactly
  runtime.txt's modules), adds WinSW as the service wrapper (pinned, checked by sha256), and compiles relayarr.iss with
  Inno Setup 7. No app is in it: Relayarr fetches upstream's own Windows builds of the ones chosen on its page.

  What it installs is the runtime: Java, WinSW and its relayarr-service.xml, the launcher and the key
  bundles are checked with, in Program Files; and the Relayarr it was built with, in app\, which the launcher runs
  until Relayarr updates itself to a newer bundle.

    ./gradlew buildFatJar bundle relaunchJar '-Prelayarr.code=<n>'
    windows/build-installer.ps1 -Version 0.1.<n>

  A release's installer is built from that release's jar: its code (the count of main's commits, as the release
  workflow counts them) and version, so Relayarr compares itself with later releases correctly. Without a code it's
  0.1.0, and every release looks newer to it.

.PARAMETER Jdk
  Eclipse Temurin's JDK, of the Java runtime.txt names (THIRD-PARTY.md names it): the one jlink makes the runtime from.
  Defaults to JAVA_HOME.

.PARAMETER Iscc
  Inno Setup 7's compiler, ISCC.exe. Defaults to one on PATH, then Inno Setup 7's usual folders.

.PARAMETER Theme
  light or dark: a build that always looks so, for pictures of it. Left out, it's light or dark as Windows is.
#>
param(
    [Parameter(Mandatory = $true)][string]$Version,
    [string]$Jar = (Join-Path $PSScriptRoot '..\build\libs\relayarr.jar'),
    [string]$BundleInfo = (Join-Path $PSScriptRoot '..\build\bundle-info\bundle.info'),
    [string]$Launcher = (Join-Path $PSScriptRoot '..\build\relaunch\relaunch.jar'),
    [string]$Key = (Join-Path $PSScriptRoot '..\launcher\update-key.pem'),
    [string]$OutDir = (Join-Path $PSScriptRoot '..\build\windows'),
    [string]$Jdk = $env:JAVA_HOME,
    [string]$Iscc,
    [string]$Theme,
    # A build that installs nothing and walks through its pages, for pictures of them.
    [switch]$Preview
)

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

# WinSW 2.12.0's build for .NET Framework 4.6.1, which every Windows 10 and 11 has. MIT (licenses\WinSW.txt).
$WinSwUrl = 'https://github.com/winsw/winsw/releases/download/v2.12.0/WinSW.NET461.exe'
$WinSwSha256 = 'b5066b7bbdfba1293e5d15cda3caaea88fbeab35bd5b38c41c913d492aadfc4f'

# What the runtime is: its number, its Java and exactly its modules, kept in runtime.txt beside this.
$runtimeFile = @{}
foreach ($line in Get-Content -LiteralPath (Join-Path $PSScriptRoot 'runtime.txt')) {
    if ($line -match '^([a-z]+)=(.*)$') { $runtimeFile[$Matches[1]] = $Matches[2].Trim() }
}
$RuntimeModules = $runtimeFile['modules'] -split ','

function Invoke-Tool([string]$Exe, [string[]]$Arguments) {
    & $Exe @Arguments
    if ($LASTEXITCODE -ne 0) { throw "$Exe failed ($LASTEXITCODE): $($Arguments -join ' ')" }
}

function Get-FullPath([string]$Path) { $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Path) }
$Jar = Get-FullPath $Jar
$BundleInfo = Get-FullPath $BundleInfo
$Launcher = Get-FullPath $Launcher
$Key = Get-FullPath $Key
$OutDir = Get-FullPath $OutDir

if (-not (Test-Path $Jar)) { throw "No jar at $Jar (./gradlew buildFatJar)" }
if (-not (Test-Path $Launcher)) { throw "No launcher at $Launcher (./gradlew relaunchJar)" }
# The launcher is relaunch's release, as launcher\relaunch.SHA256SUMS pins it: any other jar is refused.
$sums = Join-Path $PSScriptRoot '..\launcher\relaunch.SHA256SUMS'
$pinned = (Get-Content -LiteralPath $sums | ForEach-Object { if ($_ -match '^([0-9a-f]{64})  relaunch\.jar$') { $Matches[1] } } | Select-Object -First 1)
$launcherSum = (Get-FileHash -LiteralPath $Launcher -Algorithm SHA256).Hash.ToLowerInvariant()
if (-not $pinned -or $launcherSum -ne $pinned) { throw "$Launcher's sha256 is $launcherSum, not relaunch.jar's in $($sums): ./gradlew relaunchJar" }
if (-not (Test-Path $Key)) { throw "No update key at $Key" }
# The Relayarr it installs must run on the runtime it installs: its bundle.info names the Windows runtime it needs,
# which relayarr-service.xml says this one is.
if (-not (Test-Path $BundleInfo)) { throw "No bundle.info at $BundleInfo (./gradlew bundle)" }
$info = @{}
foreach ($line in Get-Content -LiteralPath $BundleInfo) {
    if ($line -match '^([^=]+)=(.*)$' -and -not $info.ContainsKey($Matches[1])) { $info[$Matches[1]] = $Matches[2] }
}
$runtime = [regex]::Match((Get-Content -Raw (Join-Path $PSScriptRoot 'relayarr-service.xml')), '<env name="LAUNCHER_RUNTIME" value="([0-9]+)"').Groups[1].Value
if ($info['name'] -ne 'relayarr' -or -not $runtime -or $info['minWindowsRuntime'] -ne $runtime) {
    throw "$BundleInfo is for Windows runtime '$($info['minWindowsRuntime'])', and relayarr-service.xml's is '$runtime'"
}
if ($runtimeFile['runtime'] -ne $runtime) { throw "runtime.txt is runtime '$($runtimeFile['runtime'])', and relayarr-service.xml's is '$runtime'" }
if ($info['version'] -ne $Version) { throw "$BundleInfo is version '$($info['version'])', not $($Version): build the jar with its code" }
if (-not $Jdk -or -not (Test-Path (Join-Path $Jdk 'bin\jlink.exe'))) { throw "No JDK at '$Jdk': pass -Jdk, or set JAVA_HOME" }
# The runtime is made from Eclipse Temurin's JDK, of runtime.txt's Java, as THIRD-PARTY.md says: any other is refused.
$release = Get-Content -Raw (Join-Path $Jdk 'release') -ErrorAction SilentlyContinue
$vendor = if ($release -match '(?m)^IMPLEMENTOR="([^"]*)"') { $Matches[1] } else { '' }
$major = if ($release -match '(?m)^JAVA_VERSION="(\d+)') { [int]$Matches[1] } else { 0 }
if ($vendor -ne 'Eclipse Adoptium' -or "$major" -ne $runtimeFile['java']) {
    throw "The JDK at '$Jdk' is '$vendor' $major, not Eclipse Temurin (Eclipse Adoptium) $($runtimeFile['java']): pass -Jdk with one"
}
if (-not $Iscc) {
    $found = Get-Command ISCC.exe -ErrorAction SilentlyContinue
    $Iscc = if ($found) { $found.Source } else {
        @("$env:LOCALAPPDATA\Programs\Inno Setup 7\ISCC.exe", "$env:ProgramFiles\Inno Setup 7\ISCC.exe") |
            Where-Object { Test-Path $_ } | Select-Object -First 1
    }
    if (-not $Iscc) { throw 'No Inno Setup 7 (ISCC.exe): pass -Iscc' }
}

$stage = Join-Path $OutDir 'stage'
$cache = Join-Path $OutDir 'cache'
if (Test-Path $stage) { Remove-Item -Recurse -Force $stage }
New-Item -ItemType Directory -Force $stage, $cache | Out-Null

Write-Host 'Relayarr, which the launcher runs until it updates itself'
$app = Join-Path $stage 'app'
New-Item -ItemType Directory -Force $app | Out-Null
Copy-Item $Jar (Join-Path $app 'relayarr.jar')
Copy-Item $BundleInfo (Join-Path $app 'bundle.info')

Write-Host 'The launcher, and the key it checks bundles with'
Copy-Item $Launcher (Join-Path $stage 'relaunch.jar')
Copy-Item $Key (Join-Path $stage 'update-key.pem')

Write-Host 'Its Java runtime'
# Exactly runtime.txt's modules, so every Setup of one runtime has the same; the jars may need none beyond them
# (./gradlew checkWindowsRuntime says so first, this again).
$jdeps = Join-Path $Jdk 'bin\jdeps.exe'
foreach ($jarFile in $Jar, $Launcher) {
    $found = (& $jdeps --ignore-missing-deps --print-module-deps --multi-release $runtimeFile['java'] $jarFile | Select-Object -Last 1).Trim()
    if ($LASTEXITCODE -ne 0 -or -not $found) { throw "jdeps found no modules in $jarFile" }
    $missing = @($found -split ',' | Where-Object { $RuntimeModules -notcontains $_ })
    if ($missing.Count) { throw "$jarFile needs $($missing -join ', '), which runtime $runtime doesn't have: a new runtime (runtime.txt)" }
}
$modules = $RuntimeModules -join ','
Write-Host "  $modules"
Invoke-Tool (Join-Path $Jdk 'bin\jlink.exe') @(
    '--add-modules', $modules, '--output', (Join-Path $stage 'runtime'),
    '--strip-debug', '--no-header-files', '--no-man-pages', '--compress=zip-6'
)

Write-Host 'The service wrapper'
$winsw = Join-Path $cache 'WinSW.NET461.exe'
if (-not (Test-Path $winsw) -or (Get-FileHash $winsw -Algorithm SHA256).Hash -ne $WinSwSha256) {
    Invoke-WebRequest -UseBasicParsing $WinSwUrl -OutFile $winsw
}
$hash = (Get-FileHash $winsw -Algorithm SHA256).Hash
if ($hash -ne $WinSwSha256) { throw "WinSW's sha256 is $hash, not $WinSwSha256" }
Copy-Item $winsw (Join-Path $stage 'relayarr-service.exe')
Copy-Item (Join-Path $PSScriptRoot 'relayarr-service.xml') $stage
Copy-Item (Join-Path $PSScriptRoot 'relayarr.ico') $stage
Copy-Item -Recurse (Join-Path $PSScriptRoot 'licenses') (Join-Path $stage 'licenses')
Copy-Item (Join-Path $PSScriptRoot '..\LICENSE') $stage
Copy-Item (Join-Path $PSScriptRoot '..\THIRD-PARTY.md') $stage

Write-Host 'The installer'
$defines = @('/Q', "/DVersion=$Version", "/DStage=$stage", "/O$OutDir")
if ($Theme) { $defines += "/DTheme=$Theme" }
if ($Preview) { $defines += '/DPreview=1'; $defines += '/FRelayarr-Setup-preview' }
Invoke-Tool $Iscc ($defines + (Join-Path $PSScriptRoot 'relayarr.iss'))
if ($Preview) { Write-Host (Join-Path $OutDir 'Relayarr-Setup-preview.exe'); return }
$setup = Join-Path $OutDir "Relayarr-Setup-$Version.exe"
$sum = (Get-FileHash $setup -Algorithm SHA256).Hash.ToLower()
[IO.File]::WriteAllText("$setup.sha256", "$sum  Relayarr-Setup-$Version.exe`n")
Write-Host ("{0} ({1:N0} MB)" -f $setup, ((Get-Item $setup).Length / 1MB))
