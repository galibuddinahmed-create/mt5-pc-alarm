# Removes the MT5 PC Alarm bridge: stops it, deletes the scheduled task, the program and the desktop
# shortcut. Keeps link.txt in %USERPROFILE%\MT5PcAlarm, so installing again works with the same phone
# app. Delete that folder yourself if you never want it back.

$ErrorActionPreference = 'Stop'
$taskName = 'MT5 PC Alarm bridge'
$installDir = Join-Path $env:USERPROFILE 'MT5PcAlarm'

if (Get-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue) {
    Stop-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue
    Unregister-ScheduledTask -TaskName $taskName -Confirm:$false
}
Get-Process MT5PcAlarmBridge -ErrorAction SilentlyContinue | Stop-Process -Force
Start-Sleep -Seconds 1
Remove-Item (Join-Path $installDir 'MT5PcAlarmBridge.exe'), (Join-Path $installDir 'state.txt') -ErrorAction SilentlyContinue
Remove-Item (Join-Path ([Environment]::GetFolderPath('Desktop')) 'Test MT5 phone alarm.lnk') -ErrorAction SilentlyContinue
Write-Host "Removed '$taskName'. link.txt is kept in $installDir."
