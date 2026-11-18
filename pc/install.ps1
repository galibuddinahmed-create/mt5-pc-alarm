# Builds MT5 PC Alarm for Windows from the source in this folder and installs (or updates) it for the
# current Windows user. You normally don't need this: download MT5-PC-Alarm-Windows.exe from the
# repository's Releases page and double-click it - that copy has the link to your phone built in.
#
# A copy built here has no built-in link, so it uses %USERPROFILE%\MT5PcAlarm\link.txt. If that file is
# missing, a new link is made - and then the phone app must be rebuilt with it (GitHub secrets LINK_TOPIC
# and LINK_KEY), and the downloadable app too.
# Plain ASCII: Windows PowerShell 5.1 misreads other characters in scripts without a BOM.

$ErrorActionPreference = 'Stop'
$installDir = Join-Path $env:USERPROFILE 'MT5PcAlarm'
$link = Join-Path $installDir 'link.txt'
New-Item -ItemType Directory -Force -Path $installDir | Out-Null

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

$exe = Join-Path $PSScriptRoot 'build\MT5PcAlarm.exe'
& (Join-Path $PSScriptRoot 'build.ps1') -Out $exe
$p = Start-Process $exe -ArgumentList '--install', '--quiet' -PassThru -Wait
if ($p.ExitCode -ne 0) { throw "Installing failed (exit code $($p.ExitCode)); see $installDir\bridge.log." }
Write-Host 'Installed MT5 PC Alarm: look for the bell icon by the clock. It starts when you log in to Windows.'
