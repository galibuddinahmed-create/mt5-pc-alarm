# Makes a spare MT5 terminal show three real Alert() pop-ups (MT5PcAlarmTest.mq5), so the bridge can be
# tested end to end without waiting for an indicator. Opens the terminal with a start-up config that runs
# the script on a EURUSD H1 chart, waits, then closes the terminal again. No trading.
#
#   powershell -ExecutionPolicy Bypass -File run-test-alerts.ps1 [-Terminal "Ultima Markets"] [-WaitSeconds 25]
#
# Pick a terminal that isn't open (only one copy of each MT5 can run). Plain ASCII: PowerShell 5.1.

param(
    [string]$Terminal = 'Ultima Markets',
    [int]$WaitSeconds = 25
)
$ErrorActionPreference = 'Stop'

$root = Join-Path $env:APPDATA 'MetaQuotes\Terminal'
$data = Get-ChildItem $root -Directory | Where-Object {
    $o = Join-Path $_.FullName 'origin.txt'
    (Test-Path $o) -and ((Get-Content $o -Raw) -like "*$Terminal*")
} | Select-Object -First 1
if (-not $data) { throw "No MT5 data folder whose origin.txt mentions '$Terminal'." }
$install = (Get-Content (Join-Path $data.FullName 'origin.txt') -Raw).Trim()
$exe = Join-Path $install 'terminal64.exe'
if (Get-Process terminal64 -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq $exe }) {
    throw "$Terminal is already open. Close it first, or pick another terminal with -Terminal."
}

# Put the test script in place and compile it.
$scripts = Join-Path $data.FullName 'MQL5\Scripts'
Copy-Item (Join-Path $PSScriptRoot 'MT5PcAlarmTest.mq5') $scripts -Force
$compileLog = Join-Path $env:TEMP 'MT5PcAlarmTest-compile.log'
Start-Process (Join-Path $install 'metaeditor64.exe') -ArgumentList "/compile:`"$scripts\MT5PcAlarmTest.mq5`"", "/log:`"$compileLog`"" -Wait
if (-not (Test-Path (Join-Path $scripts 'MT5PcAlarmTest.ex5'))) { throw "The test script didn't compile; see $compileLog." }

$config = Join-Path $env:TEMP 'MT5PcAlarmTest.ini'
[IO.File]::WriteAllText($config, "[StartUp]`r`nScript=MT5PcAlarmTest`r`nSymbol=EURUSD`r`nPeriod=H1`r`n", [Text.Encoding]::Unicode)

Write-Host "$(Get-Date -Format 'HH:mm:ss') Opening $Terminal with the test script..."
$proc = Start-Process $exe -ArgumentList "/config:`"$config`"" -PassThru
Start-Sleep -Seconds $WaitSeconds
Write-Host "$(Get-Date -Format 'HH:mm:ss') Closing $Terminal."
if (-not $proc.HasExited) {
    [void]$proc.CloseMainWindow()
    if (-not $proc.WaitForExit(20000)) { $proc.Kill() }
}
Write-Host 'Done.'
