# Runs one case with run-case.ps1 and records a JFR profile of it (settings=profile, $Seconds long) into
# <case>\profile.jfr. The recording is started with jcmd once the first 60 s benchmark window is written: a recording
# requested on the java command line never produced a file under this harness, a jcmd one does.
# Read it with: jfr print --json --events jdk.ExecutionSample <case>\profile.jfr (or jfr view hot-methods ...).
param(
    [Parameter(Mandatory)] [string] $Root,
    [Parameter(Mandatory)] [string] $Label,
    [string[]] $JvmArgs = @(),
    [int] $Windows = 3,
    [int] $TimeoutMinutes = 8,
    [int] $Seconds = 60
)
$ErrorActionPreference = "Stop"
$case = Join-Path $Root $Label
$csv = Join-Path $case "logs\bench-fps.csv"
$jfr = Join-Path $case "profile.jfr"
$before = @(Get-CimInstance Win32_Process -Filter "name='java.exe'" | ForEach-Object { $_.ProcessId })
$job = Start-Job -ScriptBlock {
    param($script, $r, $l, $j, $w, $t)
    & $script -Root $r -Label $l -JvmArgs $j -Windows $w -TimeoutMinutes $t
} -ArgumentList (Join-Path $PSScriptRoot "run-case.ps1"), $Root, $Label, $JvmArgs, $Windows, $TimeoutMinutes
$deadline = (Get-Date).AddMinutes($TimeoutMinutes)
$gamePid = $null
while (-not $gamePid -and (Get-Date) -lt $deadline -and $job.State -eq 'Running') {
    Start-Sleep -Seconds 2
    $gamePid = Get-CimInstance Win32_Process -Filter "name='java.exe'" |
        Where-Object { $before -notcontains $_.ProcessId -and $_.CommandLine -like '*devlaunch*' } |
        Select-Object -First 1 -ExpandProperty ProcessId
}
while ((Get-Date) -lt $deadline -and $job.State -eq 'Running' -and -not ((Test-Path $csv) -and @(Get-Content $csv).Length -ge 2)) {
    Start-Sleep -Seconds 2
}
if ($gamePid -and $job.State -eq 'Running') {
    & jcmd $gamePid JFR.start name=bench settings=profile duration="$($Seconds)s" filename="$jfr" | Out-Null
    "$Label: JFR started on pid $gamePid"
} else {
    "$Label: the game did not reach its first window, no JFR"
}
Receive-Job -Wait -AutoRemoveJob $job
if (Test-Path $jfr) { "$Label: $jfr ($((Get-Item $jfr).Length) bytes)" }
