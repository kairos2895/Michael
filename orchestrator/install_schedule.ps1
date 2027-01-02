<#
.SYNOPSIS
Registers (or removes) the Michael daily sync/train Task Scheduler task with catch-up.

.DESCRIPTION
Runs at the chosen daily local time when the laptop is on and online. If the laptop was
off or offline at that time, Windows Task Scheduler catches up on wake/logon and every
30 minutes while `sync_and_train.py train --scheduled` enforces:
  - Run at most once per daily slot.
  - Probe real internet reachability before contacting Drive or Kaggle.
  - Skip catch-up when fewer than `-MinLeadMinutes` (default 60) remain before the next day's run.
No administrator rights required (runs interactively as the current user only).
#>
[CmdletBinding()]
param(
    [ValidatePattern('^([01]\d|2[0-3]):([0-5]\d)$')]
    [string]$Time = "21:30",

    [ValidateRange(1, 720)]
    [int]$MinLeadMinutes = 60,

    [ValidatePattern('^[A-Za-z0-9_-]{1,64}$')]
    [string]$TaskName = "MichaelDailySync",

    [switch]$Uninstall
)

Set-StrictMode -Version Latest
$ErrorActionPreference = "Stop"

if ($Uninstall) {
    Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false -ErrorAction SilentlyContinue
    Write-Host "Removed scheduled task '$TaskName' (if it existed)."
    exit 0
}

$RepoRoot = Split-Path -Parent $PSScriptRoot
$PythonExe = Join-Path $RepoRoot ".venv\Scripts\python.exe"
$ScriptPath = Join-Path $RepoRoot "orchestrator\sync_and_train.py"

foreach ($p in @($PythonExe, $ScriptPath)) {
    if (-not (Test-Path -LiteralPath $p -PathType Leaf)) {
        throw "Required file not found: $p"
    }
    $item = Get-Item -LiteralPath $p
    if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) {
        throw "Refusing to schedule symlink/reparse point: $p"
    }
}

$parts = $Time.Split(":")
$Hour = [int]$parts[0]
$Minute = [int]$parts[1]
$StartAt = [DateTime]::Today.AddHours($Hour).AddMinutes($Minute)
$RepDuration = New-TimeSpan -Minutes (1440 - $MinLeadMinutes)

$ArgsStr = "`"$ScriptPath`" train --scheduled --schedule-time $Time --min-lead-minutes $MinLeadMinutes"
$Action = New-ScheduledTaskAction -Execute $PythonExe -Argument $ArgsStr -WorkingDirectory $RepoRoot

$DailyTrigger = New-ScheduledTaskTrigger -Daily -At $StartAt
$RepeatHelper = New-ScheduledTaskTrigger -Once -At $StartAt `
    -RepetitionInterval (New-TimeSpan -Minutes 30) `
    -RepetitionDuration $RepDuration
$DailyTrigger.Repetition = $RepeatHelper.Repetition

$CurrentUser = "$env:USERDOMAIN\$env:USERNAME"
$LogonTrigger = New-ScheduledTaskTrigger -AtLogOn -User $CurrentUser
$LogonTrigger.Delay = "PT1M"

$Settings = New-ScheduledTaskSettingsSet `
    -StartWhenAvailable `
    -RunOnlyIfNetworkAvailable `
    -AllowStartIfOnBatteries `
    -DontStopIfGoingOnBatteries `
    -MultipleInstances IgnoreNew `
    -ExecutionTimeLimit (New-TimeSpan -Minutes 55)

$Principal = New-ScheduledTaskPrincipal -UserId $CurrentUser -LogonType Interactive -RunLevel Limited

Register-ScheduledTask `
    -TaskName $TaskName `
    -Action $Action `
    -Trigger @($DailyTrigger, $LogonTrigger) `
    -Settings $Settings `
    -Principal $Principal `
    -Description "Michael daily encrypted Drive sync & Kaggle trigger (catches up when online, >= ${MinLeadMinutes}m before next run)." `
    -Force | Out-Null

Write-Host "Registered scheduled task '$TaskName':"
Write-Host "  Daily time:       $Time local (catches up on wake/logon + every 30m when online)"
Write-Host "  Catch-up cutoff:  skips if < $MinLeadMinutes min remain before next day's $Time run"
Write-Host "  To remove later:  .\orchestrator\install_schedule.ps1 -Uninstall"
