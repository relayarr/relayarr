# Run by the installer (relayarr.iss) once it has started the service: waits until Relayarr answers its handshake. Exits 0
# once it does, 1 as soon as the service has stopped (a setting that stops it, a crash: Windows starts it again by
# itself, but the installer says so rather than waiting), 2 after the time given. Run as a program of its own so the
# installer's window keeps drawing meanwhile.
#
# It also writes to AddressFile this PC's IPv4 address on its network (the adapter with the default route), for the
# installer's last page: phones and TVs don't find a Windows PC by its name.
param([int]$Port = 8789, [int]$Seconds = 90, [string]$AddressFile)

if ($AddressFile) {
    try {
        # The default route's adapter, and its IPv4 address (Get-NetIPConfiguration says the same in seconds, not ms).
        $address = Get-NetRoute -DestinationPrefix 0.0.0.0/0 -ErrorAction Stop | Sort-Object RouteMetric |
            Select-Object -First 1 | Get-NetIPAddress -AddressFamily IPv4 -ErrorAction Stop |
            Select-Object -First 1 -ExpandProperty IPAddress
        if ($address) { Set-Content -Encoding ascii $AddressFile $address }
    } catch {
        # The last page names the PC instead.
    }
}

$deadline = (Get-Date).AddSeconds($Seconds)
while ((Get-Date) -lt $deadline) {
    try {
        if ((Invoke-WebRequest -UseBasicParsing "http://localhost:$Port/couchdog/source" -TimeoutSec 2).StatusCode -eq 200) { exit 0 }
    } catch {
        # Not listening yet.
    }
    if ((Get-Service Relayarr).Status -eq 'Stopped') { exit 1 }
    Start-Sleep -Milliseconds 500
}
exit 2
