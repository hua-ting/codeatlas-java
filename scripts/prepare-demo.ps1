param([string]$JavaHome = '')
$ErrorActionPreference = 'Stop'
$repo = Split-Path $PSScriptRoot -Parent
if (-not $JavaHome) {
    $jdks = Join-Path (Split-Path $repo -Parent) '.tools/java21'
    if (Test-Path -LiteralPath $jdks) {
        $JavaHome = Get-ChildItem -LiteralPath $jdks -Directory |
            Select-Object -First 1 -ExpandProperty FullName
    }
    if (-not $JavaHome) { $JavaHome = $env:JAVA_HOME }
}
$work = Join-Path $repo ('backend/target/demo-' + [guid]::NewGuid().ToString('N'))
$source = Join-Path $work 'fixture/Library.java'
$classes = Join-Path $work 'classes'
$output = Join-Path $repo 'dependencies/demo'
New-Item -ItemType Directory -Path (Split-Path $source -Parent), $classes, $output -Force | Out-Null
'package fixture; public class Library { public static String hello() { return "hello"; } }' |
    Set-Content -LiteralPath $source -Encoding utf8
& (Join-Path $JavaHome 'bin/javac.exe') '-proc:none' '--release' '21' '-d' $classes $source
if ($LASTEXITCODE -ne 0) { throw 'Demo compilation failed' }
$jar = Join-Path $output 'fixture-library.jar'
& (Join-Path $JavaHome 'bin/jar.exe') '--create' '--file' $jar '-C' $classes '.'
if ($LASTEXITCODE -ne 0) { throw 'Demo packaging failed' }
$jar
