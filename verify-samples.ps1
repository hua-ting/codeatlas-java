param(
    [string]$BaseUrl = 'http://127.0.0.1:8087',
    [string]$OutputPath = ''
)
$ErrorActionPreference = 'Stop'
$results = @()
$api = $BaseUrl.TrimEnd('/') + '/api/v1/repositories'
foreach ($sample in @('shop', 'resolution', 'spring-petclinic', 'gs-rest-service/complete')) {
    $root = Join-Path $PSScriptRoot ('samples/' + $sample)
    if (-not (Test-Path -LiteralPath $root)) { throw "Missing sample: $sample" }
    $body = @{sourcePath=[System.IO.Path]::GetFullPath($root)} | ConvertTo-Json
    $analysis = Invoke-RestMethod -Method Post -Uri ($api + '/analyze') -ContentType 'application/json' -Body $body -TimeoutSec 60
    $prefix = $api + '/' + $analysis.snapshotId
    $graph = Invoke-RestMethod -Uri ($prefix + '/graph')
    $verifiedRanges = 0
    foreach ($node in $graph.nodes) {
        $query = '/source?filePath=' + [uri]::EscapeDataString($node.filePath) + '&startLine=' + $node.startLine + '&endLine=' + $node.endLine
        if (($node.endLine - $node.startLine) -ge 500) { throw "Symbol exceeds this verification script's 500-line limit: $($node.id)" }
        $source = Invoke-RestMethod -Uri ($prefix + $query)
        $original = [System.IO.File]::ReadAllText((Join-Path $root $node.filePath))
        $lines = [regex]::Split($original, '\r\n|\r|\n')
        $expected = ($lines[($node.startLine - 1)..($node.endLine - 1)]) -join [char]10
        if ($source.content -cne $expected) { throw "Source mismatch: $($node.id)" }
        $verifiedRanges++
    }
    $entryCount = 0
    foreach ($entry in @($graph.nodes | Where-Object entryPoint)) {
        $trace = Invoke-RestMethod -Uri ($prefix + '/trace?symbolKey=' + [uri]::EscapeDataString($entry.id) + '&depth=4')
        if ($entry.id -notin @($trace.nodes.id)) { throw "Missing entry in trace: $($entry.id)" }
        $entryCount++
    }
    $calls = @($graph.edges | Where-Object kind -eq 'CALLS')
    $verifiedCalls = 0
    foreach ($edge in $calls) {
        if (-not $edge.reasonCode -or $edge.reasonCode -eq 'LEGACY_UNCLASSIFIED') { throw "Missing reason code: $($edge.expression)" }
        if ($edge.callColumn -lt 1 -or $edge.callEndLine -lt $edge.callLine) { throw "Invalid call range: $($edge.expression)" }
        if ($edge.target -and $edge.target -notin @($graph.nodes.id)) { throw "Missing target: $($edge.target)" }
        $original = [System.IO.File]::ReadAllText((Join-Path $root $edge.filePath))
        $lines = [regex]::Split($original, '\r\n|\r|\n')
        if ($edge.callEndLine -gt $lines.Count -or $edge.callColumn -gt $lines[$edge.callLine - 1].Length) { throw "Call outside source: $($edge.expression)" }
        $query = '/source?filePath=' + [uri]::EscapeDataString($edge.filePath) + '&startLine=' + $edge.callLine + '&endLine=' + $edge.callEndLine
        $evidence = Invoke-RestMethod -Uri ($prefix + $query)
        $expected = ($lines[($edge.callLine - 1)..($edge.callEndLine - 1)]) -join [char]10
        if ($evidence.content -cne $expected) { throw "Call evidence mismatch: $($edge.expression)" }
        $verifiedCalls++
    }
    $reasonCounts = [ordered]@{}
    $calls | Group-Object reasonCode | Sort-Object Name | ForEach-Object { $reasonCounts[$_.Name] = $_.Count }
    $siteCount = @($calls | ForEach-Object { @($_.source, $_.filePath, $_.callLine, $_.callColumn, $_.callEndLine, $_.expression) | ConvertTo-Json -Compress } | Select-Object -Unique).Count
    $results += [ordered]@{
        sample=$sample
        snapshotId=$analysis.snapshotId
        symbolCount=$graph.nodes.Count
        totalEdges=$graph.edges.Count
        calls=$calls.Count
        callSites=$siteCount
        reasonCounts=$reasonCounts
        resolved=@($calls | Where-Object resolution -eq 'RESOLVED').Count
        inferred=@($calls | Where-Object resolution -eq 'INFERRED').Count
        ambiguous=@($calls | Where-Object resolution -eq 'AMBIGUOUS').Count
        unresolved=@($calls | Where-Object resolution -eq 'UNRESOLVED').Count
        verifiedSourceRanges=$verifiedRanges
        verifiedEntryTraces=$entryCount
        verifiedCallEvidence=$verifiedCalls
        diagnostics=$graph.diagnostics
    }
}
$json = $results | ConvertTo-Json -Depth 8
if ($OutputPath) { [System.IO.File]::WriteAllText([System.IO.Path]::GetFullPath($OutputPath), $json) }
$json
