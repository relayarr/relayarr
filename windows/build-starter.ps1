<#
.SYNOPSIS
  Builds the starter (starter\, docs/setup.md): <Name>.exe, which runs what <Name>.xml beside it says, as whoever is
  signed in. With the C# compiler of the .NET Framework every Windows 10 and 11 has, so nothing is downloaded for it.

  The same source gives the same file, byte for byte, in every release: an antivirus judges an unsigned program by how
  long it has known that very file. So its version is its own (-Version), raised with a change to it, never the release's.

    windows/build-starter.ps1 -Name Relayarr -Icon relayarr.ico -Out Relayarr.exe

.PARAMETER Cut
  One a test can end at any step of a move (install-test.ps1). Never in a release's Setup.
#>
param(
    [Parameter(Mandatory = $true)][string]$Name,
    [Parameter(Mandatory = $true)][string]$Icon,
    [Parameter(Mandatory = $true)][string]$Out,
    [string]$Version = '1.2.0',
    [switch]$Cut
)
$ErrorActionPreference = 'Stop'
$Out = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Out)
$Icon = (Resolve-Path -LiteralPath $Icon).Path

# What Task Manager and Windows' question for an administrator call it.
$info = [IO.Path]::ChangeExtension($Out, '.info.cs')
Set-Content -Encoding utf8 $info @"
using System.Reflection;
[assembly: AssemblyTitle("$Name")]
[assembly: AssemblyProduct("$Name")]
[assembly: AssemblyCompany("$Name")]
[assembly: AssemblyVersion("$Version")]
[assembly: AssemblyInformationalVersion("$Version")]
"@
$sources = Get-ChildItem (Join-Path $PSScriptRoot 'starter') -Recurse -Filter *.cs | Sort-Object Name | ForEach-Object FullName
$define = if ($Cut) { '/define:CUT' } else { '/define:RELEASE' }
try {
    & "$env:SystemRoot\Microsoft.NET\Framework64\v4.0.30319\csc.exe" /nologo /warnaserror /target:winexe /platform:x64 /optimize+ /codepage:65001 $define `
        "/out:$Out" "/win32icon:$Icon" "/win32manifest:$(Join-Path $PSScriptRoot 'starter\shared\starter.manifest')" /r:Microsoft.CSharp.dll /r:System.Core.dll /r:System.Xml.Linq.dll /r:System.ServiceProcess.dll $info $sources
    if ($LASTEXITCODE -ne 0) { throw "The starter didn't compile ($LASTEXITCODE)" }
} finally {
    Remove-Item $info
}

# What this compiler makes up each time: when it ran, and the module's id, as bytes and as a name in it. In their place,
# none and one made from all the rest.
$bytes = [IO.File]::ReadAllBytes($Out)
$latin = [Text.Encoding]::GetEncoding(28591) # a character a byte
# The id is all there is in its metadata's #GUID part, which the list of parts says where to find.
$metadata = $latin.GetString($bytes).IndexOf('BSJB')
$entry = $latin.GetString($bytes).IndexOf("#GUID`0", $metadata) - 8
$id = New-Object guid (, [byte[]]$bytes[($metadata + [BitConverter]::ToInt32($bytes, $entry))..($metadata + [BitConverter]::ToInt32($bytes, $entry) + 15)])
if ([BitConverter]::ToInt32($bytes, $entry + 4) -ne 16) { throw "The starter has more ids than its module's" }
function Set-Id([guid]$From, [guid]$To) {
    $text = $latin.GetString($bytes).Replace($latin.GetString($From.ToByteArray()), $latin.GetString($To.ToByteArray()))
    $text = $text.Replace($From.ToString().ToUpperInvariant(), $To.ToString().ToUpperInvariant())
    $latin.GetBytes($text)
}
[BitConverter]::GetBytes([int]0).CopyTo($bytes, [BitConverter]::ToInt32($bytes, 0x3C) + 8)
$blank = [guid]'11111111-2222-3333-4444-555555555555'
$bytes = Set-Id $id $blank
$hash = [Security.Cryptography.SHA256]::Create().ComputeHash($bytes)
$bytes = Set-Id $blank (New-Object guid (, [byte[]]$hash[0..15]))
[IO.File]::WriteAllBytes($Out, $bytes)
Write-Host "  $Name.exe $Version, sha256 $((Get-FileHash $Out -Algorithm SHA256).Hash.ToLower())"
