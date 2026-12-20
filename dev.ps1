param(
    [ValidateSet('run', 'test', 'package')]
    [string]$Task = 'run'
)
$ErrorActionPreference = 'Stop'
$previousJavaHome = $env:JAVA_HOME
$toolsRoot = Join-Path (Split-Path $PSScriptRoot -Parent) '.tools'
$localJdks = Join-Path $toolsRoot 'java21'
$selectedJdk = $null
if (Test-Path -LiteralPath $localJdks) {
    $selectedJdk = Get-ChildItem -LiteralPath $localJdks -Directory |
        Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'bin/java.exe') } |
        Select-Object -First 1 -ExpandProperty FullName
}
if ($selectedJdk) { $env:JAVA_HOME = $selectedJdk }
$taskExitCode = 0
Push-Location (Join-Path $PSScriptRoot 'backend')
try {
    if (-not $env:JAVA_HOME) { throw 'Set JAVA_HOME to JDK 21 before running this script.' }
    $java = Join-Path $env:JAVA_HOME 'bin/java.exe'
    if (-not (Test-Path -LiteralPath $java)) { throw 'JAVA_HOME does not contain bin/java.exe.' }
    Get-Command mvn -ErrorAction Stop | Out-Null
    $mavenArgs = @('-B', '-ntp')
    $localCache = Join-Path $toolsRoot 'm2'
    if (Test-Path -LiteralPath $localCache) { $mavenArgs += "-Dmaven.repo.local=$localCache" }
    switch ($Task) {
        'test' { & mvn @mavenArgs test; $taskExitCode = $LASTEXITCODE }
        'package' { & mvn @mavenArgs verify; $taskExitCode = $LASTEXITCODE }
        'run' {
            & mvn @mavenArgs verify
            $taskExitCode = $LASTEXITCODE
            if ($taskExitCode -eq 0) {
                # Run a copy so Windows does not lock the next build's output JAR.
                $runtimeDir = Join-Path 'target/runtime' (Get-Date -Format 'yyyyMMdd-HHmmssfff')
                New-Item -ItemType Directory -Path $runtimeDir -Force | Out-Null
                $runtimeJar = Join-Path $runtimeDir 'codeatlas.jar'
                Copy-Item -LiteralPath 'target/codeatlas-backend-0.1.0-SNAPSHOT.jar' -Destination $runtimeJar
                & $java -jar $runtimeJar
                $taskExitCode = $LASTEXITCODE
            }
        }
    }
} finally {
    Pop-Location
    $env:JAVA_HOME = $previousJavaHome
}
if ($taskExitCode -ne 0) { throw "Task failed with exit code $taskExitCode" }
