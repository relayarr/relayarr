<#
.SYNOPSIS
  Checks run.iss, Setup's way of running a command (exit codes, a % in a path kept), by building test-run.iss with
  Inno Setup 7 and running it. Windows only. Exits 0 when every check passes.

    windows/test-run.ps1 [-Iscc <ISCC.exe>]
#>
param([string]$Iscc)
$ErrorActionPreference = 'Stop'
if (-not $Iscc) {
    $found = Get-Command ISCC.exe -ErrorAction SilentlyContinue
    $Iscc = if ($found) { $found.Source } else {
        @("$env:LOCALAPPDATA\Programs\Inno Setup 7\ISCC.exe", "$env:ProgramFiles\Inno Setup 7\ISCC.exe") | Where-Object { Test-Path $_ } | Select-Object -First 1
    }
    if (-not $Iscc) { throw 'No Inno Setup 7 (ISCC.exe): pass -Iscc' }
}
$out = Join-Path ([IO.Path]::GetTempPath()) "relayarr-test-run-$PID"
New-Item -ItemType Directory -Force $out | Out-Null
try {
    & $Iscc /Q "/O$out" (Join-Path $PSScriptRoot 'test-run.iss')
    if ($LASTEXITCODE -ne 0) { throw "ISCC failed ($LASTEXITCODE)" }
    $result = Join-Path $out 'result.txt'
    Start-Process (Join-Path $out 'test-run.exe') -ArgumentList '/VERYSILENT', '/SUPPRESSMSGBOXES', "/RESULT=$result" -Wait
    $lines = Get-Content $result
    $lines
    if (-not $lines -or ($lines | Where-Object { $_ -notmatch ': ok$' })) { exit 1 }
    exit 0
} finally {
    Remove-Item -Recurse -Force $out -ErrorAction SilentlyContinue
}
