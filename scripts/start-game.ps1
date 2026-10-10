param(
    [string]$UiPath = (Join-Path $PSScriptRoot '..\..\web_game_ui\dist'),
    [ValidateRange(1024, 65535)][int]$Port = 8080,
    [switch]$Public
)
$ErrorActionPreference = 'Stop'
$serverRoot = Split-Path $PSScriptRoot -Parent
$jar = Join-Path $serverRoot 'target\web-game-server.jar'
if (-not (Test-Path $jar) -or -not (Test-Path (Join-Path $UiPath 'index.html'))) {
    throw 'Built server or UI missing. Run scripts/build-game.ps1 first.'
}
Get-Command java -ErrorAction Stop | Out-Null

# Keep secrets out of command-line arguments and restore this shell on exit.
$names = @('DB_PASSWORD', 'GAME_UI_PATH', 'GAME_PORT', 'GAME_BIND_ADDRESS', 'GAME_SECURE_COOKIES')
$previous = @{}
foreach ($name in $names) { $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process') }
try {
    if (-not $env:DB_PASSWORD) {
        $secret = Read-Host 'PostgreSQL password for the game database user' -AsSecureString
        $env:DB_PASSWORD = [System.Net.NetworkCredential]::new('', $secret).Password
        $secret.Dispose()
    }
    $env:GAME_UI_PATH = (Resolve-Path $UiPath).Path
    $env:GAME_PORT = "$Port"
    $env:GAME_BIND_ADDRESS = '127.0.0.1'
    $env:GAME_SECURE_COOKIES = if ($Public) { 'true' } else { 'false' }
    if ($Public) {
        Write-Host "Public test mode: start scripts/start-tunnel.ps1 -Port $Port in another terminal. Use its HTTPS address."
    } else {
        Write-Host "Local access on THIS computer: http://127.0.0.1:$Port"
    }
    Write-Host 'Keep this window open. Ctrl+C stops the server; PostgreSQL retains your game.'
    & java -jar $jar
    if ($LASTEXITCODE -ne 0) { throw "Server exited with code $LASTEXITCODE. Check the database connection and startup log." }
} finally {
    foreach ($name in $names) { [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process') }
}
