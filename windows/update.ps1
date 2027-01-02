# Puts Relayarr's newest Setup in place again after one that was cut off (a power cut, as it replaced its files), which the
# starter asks for while the file `installing` is left in the install folder (starter\Own.cs); nothing else starts it.
# Relayarr's own updates are taken in place by Relayarr itself. Run as the person Relayarr runs as, by a task of theirs
# (Relayarr-Update-<their SID>, registered by Relayarr.exe): a task, as Setup stops Relayarr and what it started. What runs
# is decided here: the newest release on GitHub, from its list (relayarr.json), its Setup checked against the list's
# sha256 and against the release's signature with Relayarr's own update key, pinned below (the one in
# launcher/update-key.pem, which every release is signed with), and run silently over this install. Its log:
# logs\update.log in the install folder (Setup's own: logs\update-setup.log).

$ErrorActionPreference = 'Stop'
# Windows PowerShell 5.1 draws a progress bar for each chunk Invoke-WebRequest reads, which makes a download many
# times slower (a 140 MB installer took over a minute from this PC itself).
$ProgressPreference = 'SilentlyContinue'
Set-StrictMode -Version Latest

$Base = 'https://github.com/'
# For a test only: another place to take releases from, named in update-source.txt beside this script (the uninstaller
# removes it). Whatever it offers still has to carry the pinned key's signature.
# It must be https://, or http:// on this PC alone (127.0.0.1, localhost: a test's own list); anything else is ignored.
function Get-SourceBase([string]$Named) {
    $named = ([string]$Named).Trim().TrimEnd('/')
    if ($named -match '^https://[^/\s]+' -or $named -match '^http://(127\.0\.0\.1|localhost)(:[0-9]+)?$') { return $named + '/' }
    $null
}
$source = Join-Path $PSScriptRoot 'update-source.txt'
$sourceIgnored = $null
if (Test-Path -LiteralPath $source) {
    $named = [string](Get-Content -LiteralPath $source -TotalCount 1)
    $fromSource = Get-SourceBase $named
    if ($fromSource) { $Base = $fromSource } else { $sourceIgnored = $named }
}
$List = $Base + 'relayarr/relayarr/releases/latest/download/relayarr.json'

# A version as Windows and the list say it, to three parts: "0.1.712" and Setup's "0.1.712.0" are the same version.
function ConvertTo-Version([string]$Text) {
    $v = [version]$Text
    New-Object System.Version $v.Major, $v.Minor, ([math]::Max($v.Build, 0))
}

# Why the installer of PRODUCT (its file's own ProductVersion) isn't the one to run for LISTED over INSTALLED, or null
# when it is: it must be the version the list names, and newer than what's installed. A signature only says Relayarr
# made it, not which release it is, so an older, genuinely signed installer offered as the newest is refused here.
function Get-OfferRefusal([string]$Product, [string]$Listed, [string]$Installed) {
    # Windows pads a file's ProductVersion with spaces.
    $Product = ([string]$Product).Trim()
    try { $p = ConvertTo-Version $Product } catch { return "Its installer doesn't say its version." }
    if ($p -ne (ConvertTo-Version $Listed)) { return "Its installer is Relayarr $Product, not $Listed." }
    if ($p -le (ConvertTo-Version $Installed)) { return "Its installer is Relayarr $Product, no newer than $Installed here." }
    $null
}

# launcher/update-key.pem's modulus and exponent (RSA, PKCS #1 v1.5 over SHA-256).
$SigningModulus = 'wIarZYnkp6phtWnP6ZtsG8Rs3XC/Ca0IxG2AMyiJ5a23L+oACObnHE0D2HoQT23b5dhZLwh7UexM2CZsbiYpIclkRT38Ww8TlWOl4LUaGigXaUaWSmbL/pjERtv4x4D12tUMZNo8kpg1+ZSSNupJoI7JFrfoaLM7Ow44YeBb7vN5xZErg12eQCxljt+/y/IrZYtOS4U+fzCo5PqYqo3iyuV5HROBdrXPzumDwSmsH5T9tHZhNQWikX8kQwMIIknJj022iDflVA69pkWElv8MrToEtgmmPphZacnZIGB84bpuoghJiOznrBc+XxLKFdhC4NXMaDU1cKvus2dTf6qA7QhdcyIr4RDmEY3ezS+efYTyv26nKhWSzwWlaxWyqCNnwTnq1a8FveyNzcI/yrZAZxxUT8pglBO5dE0SpbxB9eaymJ3YjXmu3PjkcejtfUMDkTL+b/4+SC0VetBfNzTOgKGglHnXFWyv5hzCLERcxl7YZ8xtP3/KcsIM28oKuPAP'
$SigningExponent = 'AQAB'

# Whether SIGNATURE (base64) is the pinned key's over FILE's bytes.
function Test-Signed([string]$File, [string]$Signature) {
    $rsa = New-Object System.Security.Cryptography.RSACryptoServiceProvider
    try {
        $key = New-Object System.Security.Cryptography.RSAParameters
        $key.Modulus = [Convert]::FromBase64String($SigningModulus)
        $key.Exponent = [Convert]::FromBase64String($SigningExponent)
        $rsa.ImportParameters($key)
        $sha = [System.Security.Cryptography.SHA256]::Create()
        $stream = [IO.File]::OpenRead($File)
        try { $hash = $sha.ComputeHash($stream) } finally { $stream.Dispose() }
        $rsa.VerifyHash($hash, [System.Security.Cryptography.CryptoConfig]::MapNameToOID('SHA256'), [Convert]::FromBase64String($Signature))
    } catch {
        $false
    } finally {
        $rsa.Dispose()
    }
}
# Relayarr's AppId in relayarr.iss: Windows keeps the installed version under it, for this person.
$Uninstall = 'HKCU:\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\{5C3B8E2A-7F14-4C2B-9E61-2B7D0A9F4E31}_is1'

$logs = Join-Path $PSScriptRoot 'logs'
New-Item -ItemType Directory -Force $logs | Out-Null
$log = Join-Path $logs 'update.log'
# They stopped it from its icon, until they start it or next sign in (the starter's Stopped): a Setup would start it again.
function Test-Stopped { Test-Path -LiteralPath 'HKCU:\Software\Relayarr-Stopped' }
function Say([string]$Text) { Add-Content -LiteralPath $log -Value "$(Get-Date -Format s) $Text" }

try {
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
    if ($sourceIgnored) { Say "update-source.txt names $sourceIgnored, which isn't https:// (nor this PC's own http://): ignored." }
    if (Test-Stopped) {
        Say "It's stopped, so it isn't installed again now."
        exit 0
    }
    Say "Looking at $List."
    $installed = (Get-ItemProperty -LiteralPath $Uninstall).DisplayVersion
    $agent = "Relayarr/$installed"
    $said = (Invoke-WebRequest -UseBasicParsing -UserAgent $agent $List).Content
    # GitHub gives a release's files as bytes.
    if ($said -is [byte[]]) { $said = [Text.Encoding]::UTF8.GetString($said) }
    $release = $said | ConvertFrom-Json
    # A Setup that was cut off left its files half replaced: the newest is put in place again, whatever Windows says is here.
    if (Test-Path -LiteralPath (Join-Path $PSScriptRoot 'installing')) {
        Say 'The last Setup was cut off, so Relayarr is installed again.'
        $installed = '0.0.0'
    }
    if ([version]$release.versionName -le [version]$installed) {
        Say "Relayarr $installed is the newest ($($release.versionName)): nothing to do."
        exit 0
    }
    if (-not $release.PSObject.Properties['windows'] -or -not $release.windows) {
        Say "Relayarr $($release.versionName) names no Setup for Windows."
        exit 3
    }
    $path = [string]$release.windows.path
    if ($path -notmatch '^/relayarr/relayarr/releases/download/v[0-9.]+/Relayarr-Setup-[0-9.]+\.exe$') { throw "The list names $path, which isn't an installer." }

    $dir = Join-Path $PSScriptRoot 'updates'
    if (Test-Path $dir) { Remove-Item -Recurse -Force $dir }
    New-Item -ItemType Directory -Force $dir | Out-Null
    $setup = Join-Path $dir "Relayarr-Setup-$($release.versionName).exe"
    Say "Downloading Relayarr $($release.versionName) (this PC has $installed)."
    Invoke-WebRequest -UseBasicParsing -UserAgent $agent ($Base.TrimEnd('/') + $path) -OutFile $setup
    $sha256 = (Get-FileHash -LiteralPath $setup -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($sha256 -ne ([string]$release.windows.sha256).ToLowerInvariant()) {
        Remove-Item -Force $setup
        throw "The download isn't the installer the list describes (its sha256 is $sha256)."
    }
    $signature = if ($release.windows.PSObject.Properties['signature']) { [string]$release.windows.signature } else { '' }
    if (-not $signature -or -not (Test-Signed $setup $signature)) {
        Remove-Item -Force $setup
        throw "The installer for Relayarr $($release.versionName) isn't signed with Relayarr's key, so it isn't run."
    }
    Say "Relayarr $($release.versionName)'s installer is signed with Relayarr's key."
    $refusal = Get-OfferRefusal (Get-Item -LiteralPath $setup).VersionInfo.ProductVersion $release.versionName $installed
    if ($refusal) {
        Remove-Item -Force $setup
        throw "$refusal So it isn't run."
    }

    if (Test-Stopped) {
        Remove-Item -Recurse -Force $dir
        Say "It was stopped meanwhile, so it isn't installed again now."
        exit 0
    }
    Say "Installing Relayarr $($release.versionName)."
    $setupLog = Join-Path $logs 'update-setup.log'
    $run = Start-Process -FilePath $setup -ArgumentList '/VERYSILENT', '/SUPPRESSMSGBOXES', '/NORESTART', "/LOG=`"$setupLog`"" -Wait -PassThru
    Remove-Item -Recurse -Force $dir -ErrorAction SilentlyContinue
    if ($run.ExitCode -ne 0) { throw "Setup ended with $($run.ExitCode): $setupLog says why." }
    Say "Relayarr $($release.versionName) is installed."
} catch {
    Say "Couldn't update: $($_.Exception.Message)"
    exit 1
}
