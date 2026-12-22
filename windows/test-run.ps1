<#
.SYNOPSIS
  Checks run.iss, Setup's way of running a command (exit codes, one that can't start, folder names an account's
  profile can have, Setup working under a path with & and brackets, its wizard enabled while it waits), and library.iss, by building test-run.iss with Inno Setup 7
  and running it. Windows only. Exits 0 when every check passes.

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
# In the build folder, not %TEMP%: Defender takes a small Setup run from there for Trojan:Win32/Cloxer.
$out = Join-Path $PSScriptRoot "..\build\test-run-$PID"
New-Item -ItemType Directory -Force $out | Out-Null
try {
    & $Iscc /Q "/O$out" (Join-Path $PSScriptRoot 'test-run.iss')
    if ($LASTEXITCODE -ne 0) { throw "ISCC failed ($LASTEXITCODE)" }
    $result = Join-Path $out 'result.txt'
    $answers = Join-Path $PSScriptRoot 'test-answers.ps1'
    # Setup's own temporary folder ({tmp}, where it works) under a path with & and brackets, as under a profile like
    # C:\Users\Tom & Jerry (Admin): Setup takes it from TMP.
    $temp = Join-Path $out 'Tom & Jerry (Admin)'
    New-Item -ItemType Directory -Force $temp | Out-Null
    $was = $env:TMP, $env:TEMP
    $env:TMP = $temp; $env:TEMP = $temp
    try {
        Start-Process (Join-Path $out 'test-run.exe') -ArgumentList '/SILENT', '/SUPPRESSMSGBOXES', "/RESULT=$result", "/ANSWERS=$answers" -Wait
    } finally {
        $env:TMP, $env:TEMP = $was
    }
    $lines = Get-Content $result
    $lines
    if (-not $lines -or ($lines | Where-Object { $_ -notmatch ': ok$' })) { exit 1 }
    exit 0
} finally {
    Remove-Item -Recurse -Force $out -ErrorAction SilentlyContinue
}
