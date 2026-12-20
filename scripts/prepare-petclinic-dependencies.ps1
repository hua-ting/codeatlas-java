param([string]$MavenRepository = '')
$ErrorActionPreference = 'Stop'
$repo = Split-Path $PSScriptRoot -Parent
$output = Join-Path $repo 'dependencies/petclinic-4.2.0'
New-Item -ItemType Directory -Path $output -Force | Out-Null
$mavenArgs = @('-B', '-ntp', '-f', (Join-Path $repo 'dependencies/petclinic-pom.xml'))
if ($MavenRepository) { $mavenArgs += "-Dmaven.repo.local=$MavenRepository" }
# Use our directory so target .mvn configuration/extensions cannot be loaded.
Push-Location (Join-Path $repo 'dependencies')
try {
    & mvn @mavenArgs 'org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies' '-DincludeScope=compile' "-DoutputDirectory=$output"
    if ($LASTEXITCODE -ne 0) { throw 'Exact Petclinic dependency preparation failed; no version fallback is used.' }
    $paths = @(Get-ChildItem -LiteralPath $output -Filter '*.jar' | Sort-Object Name | ForEach-Object FullName)
    ConvertTo-Json -InputObject $paths | Set-Content -LiteralPath (Join-Path $output 'classpath.json') -Encoding utf8
    $paths
} finally { Pop-Location }
