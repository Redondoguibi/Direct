# Builds the test-only benchfps mod against the harness classpath ($Root\clientcp, the file run-case.ps1 uses) and
# writes $Out (default $Root\benchfps-1.1.0.jar). Copy it into a case's mods folder.
param([Parameter(Mandatory)][string]$Root, [string]$Out = (Join-Path $Root "benchfps-1.1.0.jar"))
$ErrorActionPreference = "Stop"
$source = Join-Path $PSScriptRoot "benchfps"
$work = Join-Path ([IO.Path]::GetTempPath()) ("benchfps-build-" + [guid]::NewGuid())
New-Item -ItemType Directory -Force (Join-Path $work "classes") | Out-Null
try {
    $files = Get-ChildItem -Recurse -Filter *.java (Join-Path $source "src") | ForEach-Object { $_.FullName }
    & javac --release 21 -proc:none "@$(Join-Path $Root 'clientcp')" -d (Join-Path $work "classes") $files
    if ($LASTEXITCODE -ne 0) { throw "javac failed" }
    Copy-Item -Recurse (Join-Path $source "resources\*") (Join-Path $work "classes")
    if (Test-Path $Out) { Remove-Item $Out }
    & jar --create --file $Out -C (Join-Path $work "classes") .
    if ($LASTEXITCODE -ne 0) { throw "jar failed" }
    Write-Output $Out
} finally {
    Remove-Item -Recurse -Force $work
}
