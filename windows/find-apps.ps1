# Run by the installer (relayarr.iss) before its "Ready to install" page: looks for Sonarr, Radarr, Prowlarr and SABnzbd
# already on this PC (their Windows services, their config files, their usual ports), and reads each one's API key from
# its own config. Writes two files:
#   -Found: one line per app for the page, "app|found|how|url": found is 1 or 0; how says where it was found and
#           whether its key was read.
#   -EnvFile: what Relayarr reads at start (relayarr.env): each found app's _URL, _API_KEY and _FOUND, so its page offers
#           "Use mine" for it. Nothing is downloaded: which apps Relayarr runs is chosen on its page.
param([string]$Found, [string]$EnvFile, [string]$UserProfile = $env:USERPROFILE)

$ErrorActionPreference = 'SilentlyContinue'

$apps = @(
    @{ Key = 'sonarr'; Title = 'Sonarr'; Port = 8989; Config = @("$env:ProgramData\Sonarr\config.xml") },
    @{ Key = 'radarr'; Title = 'Radarr'; Port = 7878; Config = @("$env:ProgramData\Radarr\config.xml") },
    @{ Key = 'prowlarr'; Title = 'Prowlarr'; Port = 9696; Config = @("$env:ProgramData\Prowlarr\config.xml") },
    @{ Key = 'sabnzbd'; Title = 'SABnzbd'; Port = 8080; Config = @("$UserProfile\AppData\Local\sabnzbd\sabnzbd.ini", "$env:ProgramData\sabnzbd\sabnzbd.ini") }
)

function Test-Port([int]$Port) {
    $client = New-Object Net.Sockets.TcpClient
    try { return $client.ConnectAsync('127.0.0.1', $Port).Wait(700) -and $client.Connected } finally { $client.Dispose() }
}

$rows = @()
$lines = @()
foreach ($app in $apps) {
    $service = Get-Service -Name $app.Title -ErrorAction SilentlyContinue
    $config = $app.Config | Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
    $port = $app.Port
    $base = ''
    $key = ''
    if ($config) {
        $text = Get-Content -LiteralPath $config -Raw
        if ($app.Key -eq 'sabnzbd') {
            if ($text -match '(?m)^\s*api_key\s*=\s*(\w+)') { $key = $Matches[1] }
            if ($text -match '(?m)^\s*port\s*=\s*(\d+)') { $port = [int]$Matches[1] }
        } else {
            if ($text -match '<ApiKey>([^<]+)</ApiKey>') { $key = $Matches[1] }
            if ($text -match '<Port>(\d+)</Port>') { $port = [int]$Matches[1] }
            if ($text -match '<UrlBase>([^<]+)</UrlBase>') { $base = '/' + $Matches[1].Trim('/') }
        }
    }
    $answers = Test-Port $port
    if (-not ($service -or $config -or $answers)) {
        $rows += "$($app.Key)|0|Relayarr can install it for you|"
        continue
    }
    $url = "http://localhost:$port$base"
    $where = if ($service) { 'Windows service' } elseif ($answers) { "answering on port $port" } else { 'installed' }
    $how = if ($key) { "$where - key read from $config" } else { "$where - its key is asked for on Relayarr's page" }
    $rows += "$($app.Key)|1|$how|$url"
    $upper = $app.Key.ToUpper()
    $lines += "${upper}_URL=$url"
    if ($key) { $lines += "${upper}_API_KEY=$key" }
    $lines += "${upper}_FOUND=$where on this PC"
}

if ($EnvFile -and $lines.Count -gt 0) { Add-Content -Encoding ascii -LiteralPath $EnvFile $lines }
# Last, and whole at once: Setup runs this while its first page shows, and takes -Found's being there as done.
if ($Found) {
    Set-Content -Encoding ascii -LiteralPath "$Found.part" $rows
    Move-Item -Force -LiteralPath "$Found.part" $Found
}
exit 0
