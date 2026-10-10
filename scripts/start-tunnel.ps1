param([ValidateRange(1024, 65535)][int]$Port = 8080)
$ErrorActionPreference = 'Stop'
Get-Command cloudflared -ErrorAction Stop | Out-Null
$health = Invoke-RestMethod -Uri "http://127.0.0.1:$Port/api/health" -TimeoutSec 10
if ($health.status -ne 'UP') { throw 'Start the game server with -Public before opening the tunnel.' }
Write-Host 'Share the HTTPS trycloudflare.com URL printed below. It lasts only while this process runs.'
Write-Host 'Use -Public on start-game.ps1 for secure cookies. Do not expose PostgreSQL or forward router ports.'
& cloudflared tunnel --url "http://127.0.0.1:$Port"
if ($LASTEXITCODE -ne 0) { throw "Tunnel exited with code $LASTEXITCODE." }
