# Builds MT5PcAlarm.exe (MT5 PC Alarm for Windows) with the C# compiler that comes with Windows
# (.NET Framework 4). Used by install.ps1 and by the GitHub build. Plain ASCII: PowerShell 5.1.
#
#   powershell -ExecutionPolicy Bypass -File build.ps1 [-Out <path to .exe>]
#
# The GitHub build first overwrites BakedLink.cs with the private link and the version.

param([string]$Out = (Join-Path $PSScriptRoot 'build\MT5PcAlarm.exe'))
$ErrorActionPreference = 'Stop'
$csc = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
if (-not (Test-Path $csc)) { throw "The C# compiler wasn't found at $csc." }
New-Item -ItemType Directory -Force -Path (Split-Path $Out) | Out-Null
$sources = 'Program.cs', 'Bridge.cs', 'DirectLink.cs', 'Fcm.cs', 'AlertWindows.cs', 'Installer.cs', 'TrayApp.cs', 'BakedLink.cs' |
    ForEach-Object { Join-Path $PSScriptRoot $_ }
& $csc /nologo /codepage:65001 /target:winexe /platform:anycpu /optimize+ `
    "/win32icon:$(Join-Path $PSScriptRoot 'app.ico')" /r:System.Windows.Forms.dll /r:System.Drawing.dll /r:System.Web.Extensions.dll `
    "/out:$Out" $sources
if ($LASTEXITCODE -ne 0) { throw "The build failed (csc exit code $LASTEXITCODE)." }
Write-Host "Built $Out"
