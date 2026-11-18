# Removes MT5 PC Alarm for Windows from this PC: closes it, stops it starting at log-in, and deletes the
# program and its shortcuts. Keeps link.txt and the log in %USERPROFILE%\MT5PcAlarm.
# Same as "MT5PcAlarm.exe --uninstall". Plain ASCII: PowerShell 5.1.

$exe = Join-Path $env:USERPROFILE 'MT5PcAlarm\MT5PcAlarm.exe'
if (Test-Path $exe) {
    Start-Process $exe -ArgumentList '--uninstall', '--quiet' -Wait
    Write-Host 'Removed MT5 PC Alarm.'
} else {
    Write-Host 'MT5 PC Alarm is not installed in this account.'
}
