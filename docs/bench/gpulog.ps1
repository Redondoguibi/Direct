# Logs every 10 s the GPU 3D use (%) of each process above 1%, one line per sample, until a file gpulog-stop.txt
# appears next to the log. Start it hidden before the runs, create the stop file after them:
#   Start-Process powershell -ArgumentList '-NoProfile','-File','gpulog.ps1','-Log','C:\bench\gpulog.txt' -WindowStyle Hidden
param([string]$Log)
$stop = Join-Path (Split-Path $Log) 'gpulog-stop.txt'
while (-not (Test-Path $stop)) {
    $t = Get-Date -Format HH:mm:ss
    $samples = (Get-Counter '\GPU Engine(*engtype_3D)\Utilization Percentage' -ErrorAction SilentlyContinue).CounterSamples | Where-Object { $_.CookedValue -gt 1 }
    $line = ($samples | Group-Object { ($_.InstanceName -split '_')[1] } | ForEach-Object {
        $procId = [int]$_.Name; $n = (Get-Process -Id $procId -ErrorAction SilentlyContinue).Name
        '{0}={1:N0}' -f $n, (($_.Group | Measure-Object CookedValue -Sum).Sum) }) -join ' '
    Add-Content -Path $Log -Value "$t $line"
    Start-Sleep -Seconds 10
}
