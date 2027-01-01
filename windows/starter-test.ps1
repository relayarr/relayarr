# Checks the starter's own parts (starter\) without installing anything: that whatever happens to its log, what the program
# prints is read, and who listens on a port; and that building it twice gives the same file. Run by the release's workflow.
$ErrorActionPreference = 'Stop'
$dir = Join-Path ([IO.Path]::GetTempPath()) ('relayarr-starter-test-' + [guid]::NewGuid())
New-Item -ItemType Directory "$dir\1", "$dir\2" | Out-Null
try {
    $sources = Get-ChildItem (Join-Path $PSScriptRoot 'starter') -Filter *.cs | Where-Object Name -ne 'Program.cs' | ForEach-Object FullName
    & "$env:SystemRoot\Microsoft.NET\Framework64\v4.0.30319\csc.exe" /nologo /target:exe /platform:x64 /codepage:65001 "/out:$dir\test.exe" `
        /r:Microsoft.CSharp.dll /r:System.Core.dll /r:System.Xml.Linq.dll /r:System.ServiceProcess.dll (Join-Path $PSScriptRoot 'starter-test.cs') $sources
    if ($LASTEXITCODE) { throw "The checks didn't compile" }
    & "$dir\test.exe" $dir
    if ($LASTEXITCODE) { throw "$LASTEXITCODE of the starter's checks failed" }
    foreach ($i in 1, 2) {
        & (Join-Path $PSScriptRoot 'build-starter.ps1') -Name Relayarr -Icon (Join-Path $PSScriptRoot 'relayarr.ico') -Out "$dir\$i\Relayarr.exe"
        Start-Sleep 2 # the compiler writes the second down
    }
    if ((Get-FileHash "$dir\1\Relayarr.exe").Hash -ne (Get-FileHash "$dir\2\Relayarr.exe").Hash) { throw 'Built twice, the starter is two different files' }
    Write-Host 'ok: the same source gives the same file'
} finally {
    Remove-Item -Recurse -Force $dir
}
