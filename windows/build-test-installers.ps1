<#
.SYNOPSIS
  Builds the two Setups install-test.ps1 needs beside the real one, from what build-installer.ps1 staged: Relayarr-cut.exe, whose
  move from the service can be cut off at any step, and Relayarr-broken.exe, whose Relayarr never starts either. Never published.
#>
param(
    [Parameter(Mandatory = $true)][string]$Version,
    [Parameter(Mandatory = $true)][string]$Stage,
    [Parameter(Mandatory = $true)][string]$OutDir,
    [Parameter(Mandatory = $true)][string]$Iscc
)
$ErrorActionPreference = 'Stop'
$Stage = (Resolve-Path -LiteralPath $Stage).Path
$OutDir = (New-Item -ItemType Directory -Force $OutDir).FullName

# Named Relayarr-…, as the cut ends all of Relayarr's programs by their names.
function Build([string]$Name) {
    & $Iscc /Q "/DVersion=$Version" /DCompression=zip/1 "/DStage=$Stage" "/O$OutDir" "/FRelayarr-$Name" (Join-Path $PSScriptRoot 'relayarr.iss')
    if ($LASTEXITCODE) { throw "$Name.exe wasn't built ($LASTEXITCODE)" }
}
& (Join-Path $PSScriptRoot 'build-starter.ps1') -Name Relayarr -Icon (Join-Path $PSScriptRoot 'relayarr.ico') -Out (Join-Path $Stage 'Relayarr.exe') -Cut
Build 'cut'
Set-Content (Join-Path $Stage 'app\relayarr.jar') 'broken'
$xml = Join-Path $Stage 'Relayarr.xml'
(Get-Content -Raw $xml) -replace '<startwithin>300<', '<startwithin>20<' | Set-Content $xml
Build 'broken'
