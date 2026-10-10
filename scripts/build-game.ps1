param([string]$UiPath = (Join-Path $PSScriptRoot '..\..\web_game_ui'))
$ErrorActionPreference = 'Stop'
$serverRoot = Split-Path $PSScriptRoot -Parent
$windowsHost = [Environment]::OSVersion.Platform -eq 'Win32NT'
$npm = if ($windowsHost) { 'npm.cmd' } else { 'npm' }
$maven = if ($windowsHost) { Join-Path $serverRoot 'mvnw.cmd' } else { Join-Path $serverRoot 'mvnw' }

if (-not (Test-Path (Join-Path $UiPath 'package-lock.json'))) {
    throw 'UI checkout not found. Clone web_game_ui beside web_game_server, or pass -UiPath.'
}
Get-Command java -ErrorAction Stop | Out-Null
Get-Command $npm -ErrorAction Stop | Out-Null

Push-Location $UiPath
try {
    & $npm ci
    if ($LASTEXITCODE -ne 0) { throw 'npm ci failed.' }
    & $npm run build
    if ($LASTEXITCODE -ne 0) { throw 'UI build failed.' }
} finally { Pop-Location }

Push-Location $serverRoot
try {
    # Integration tests require a separate test database; see README.
    & $maven -B -ntp '-DskipTests' package
    if ($LASTEXITCODE -ne 0) { throw 'Server build failed. Check Java 25 and JAVA_HOME.' }
} finally { Pop-Location }
Write-Host 'Build complete. Run scripts/start-game.ps1 to start the game.'
