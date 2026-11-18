# Installs (or updates) the MT5 PC Alarm bridge for the current Windows user.
#
# - Builds MT5PcAlarmBridge.exe from MT5PcAlarmBridge.cs and AlertWindows.cs with the C# compiler that comes with Windows.
# - Puts it in %USERPROFILE%\MT5PcAlarm (not AppData: files a packaged app such as the Claude app
#   creates under AppData go to its private copy, which Task Scheduler can't see).
# - Creates link.txt there the first time: the private relay topic and encryption key. The phone app
#   must be built with the same two values (GitHub secrets LINK_TOPIC and LINK_KEY) - see README.
# - Registers the "MT5 PC Alarm bridge" scheduled task: starts at log-on, and every 5 minutes starts it
#   again if it isn't running. No window.
# - Puts a "Test MT5 phone alarm" shortcut on the desktop.
#
# Safe to run again after changing MT5PcAlarmBridge.cs; it keeps link.txt. Remove with uninstall.ps1.
# (Kept to plain ASCII: Windows PowerShell 5.1 misreads other characters in scripts without a BOM.)

$ErrorActionPreference = 'Stop'
$taskName = 'MT5 PC Alarm bridge'
$installDir = Join-Path $env:USERPROFILE 'MT5PcAlarm'
$exe = Join-Path $installDir 'MT5PcAlarmBridge.exe'
$link = Join-Path $installDir 'link.txt'
New-Item -ItemType Directory -Force -Path $installDir | Out-Null

# Stop the running copy so its file can be replaced.
if (Get-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue) {
    Stop-ScheduledTask -TaskName $taskName -ErrorAction SilentlyContinue
}
Get-Process MT5PcAlarmBridge -ErrorAction SilentlyContinue | Stop-Process -Force
Start-Sleep -Seconds 1

$csc = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
& $csc /nologo /codepage:65001 /target:winexe /platform:anycpu /optimize+ "/out:$exe" `
    (Join-Path $PSScriptRoot 'MT5PcAlarmBridge.cs') (Join-Path $PSScriptRoot 'AlertWindows.cs')
if ($LASTEXITCODE -ne 0) { throw "Couldn't build the bridge (csc exit code $LASTEXITCODE)." }

if (-not (Test-Path $link)) {
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    $chars = 'abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789'
    $bytes = New-Object byte[] 28
    $rng.GetBytes($bytes)
    $topic = 'mt5pc' + -join ($bytes | ForEach-Object { $chars[$_ % $chars.Length] })
    $secret = New-Object byte[] 32
    $rng.GetBytes($secret)
    $text = "# MT5 PC Alarm link - keep private. The phone app is built with the same two values`r`n" +
        "# (GitHub secrets LINK_TOPIC and LINK_KEY of the mt5-pc-alarm repository).`r`n" +
        "topic=$topic`r`nkey=$([Convert]::ToBase64String($secret))`r`n"
    [IO.File]::WriteAllText($link, $text, [Text.Encoding]::ASCII)
    Write-Host "Created a new private link in $link."
    Write-Host "The phone app must be rebuilt with it (GitHub secrets LINK_TOPIC and LINK_KEY)."
}

$action = New-ScheduledTaskAction -Execute $exe -WorkingDirectory $installDir
$atLogOn = New-ScheduledTaskTrigger -AtLogOn -User "$env:USERDOMAIN\$env:USERNAME"
$every5 = New-ScheduledTaskTrigger -Once -At (Get-Date).AddMinutes(1) -RepetitionInterval (New-TimeSpan -Minutes 5)
$settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -StartWhenAvailable `
    -DontStopOnIdleEnd -ExecutionTimeLimit ([TimeSpan]::Zero) -MultipleInstances IgnoreNew
Register-ScheduledTask -TaskName $taskName -Action $action -Trigger $atLogOn, $every5 -Settings $settings `
    -Description 'Sends MetaTrader 5 alerts from this PC to the MT5 PC Alarm phone app (encrypted, via ntfy.sh).' -Force | Out-Null
Start-ScheduledTask -TaskName $taskName

# A desktop shortcut that sends a test alarm to the phone.
$desktop = [Environment]::GetFolderPath('Desktop')
$shell = New-Object -ComObject WScript.Shell
$shortcut = $shell.CreateShortcut((Join-Path $desktop 'Test MT5 phone alarm.lnk'))
$shortcut.TargetPath = $exe
$shortcut.Arguments = '--test'
$shortcut.WorkingDirectory = $installDir
$shortcut.Description = 'Rings the MT5 PC Alarm app on your phone, to check the link works'
$shortcut.IconLocation = "$env:WINDIR\System32\shell32.dll,168"
$shortcut.Save()

Write-Host "Installed '$taskName': it runs in the background whenever you're logged in."
Write-Host "Log: $(Join-Path $installDir 'bridge.log')"
