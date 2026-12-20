import assert from 'node:assert/strict';
import { readFile, writeFile, mkdir } from 'node:fs/promises';
const base = (process.env.CODEATLAS_URL || 'http://127.0.0.1:18087') + '/api/v1/repositories';
const paths = JSON.parse((await readFile('dependencies/petclinic-4.2.0/classpath.json', 'utf8')).replace(/^\uFEFF/, ''));
async function api(path, body) {
  const response = await fetch(base + path, body ? { method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body) } : {});
  const json = await response.json();
  assert.equal(response.status, 200, JSON.stringify(json));
  return json;
}
const report = { analyzerVersion: '0.4.0', generatedUtc: new Date().toISOString(), samples: {} };
for (const [name, deps] of [['shop', []], ['resolution', []], ['gs-rest-service/complete', []],
  ['spring-petclinic', paths], ['repository-demo', paths]]) {
  const analysis = await api('/analyze', { sourcePath: '../samples/' + name, dependencyPaths: deps });
  const graph = await api('/' + analysis.snapshotId + '/graph');
  assert.equal(graph.analyzerVersion, '0.4.0');
  const calls = graph.edges.filter(e => e.kind === 'CALLS');
  const access = calls.filter(e => e.dataAccess);
  let evidenceCount = 0, ranges = 0, traces = 0;
  const references = new Map();
  for (const repo of graph.repositories) for (const ev of repo.evidence) references.set(JSON.stringify(ev), ev);
  for (const edge of access) {
    for (const ev of edge.dataAccess.evidence) references.set(JSON.stringify(ev), ev);
    assert.ok(['DECLARED', 'INFERRED', 'UNSUPPORTED'].includes(edge.dataAccess.status));
    assert.ok(!edge.dataAccess.queryText || edge.dataAccess.kind === 'DECLARED_QUERY');
  }
  for (const ev of references.values()) {
    const source = await api('/' + graph.snapshotId + '/source?' + new URLSearchParams({
      filePath: ev.filePath, startLine: ev.startLine, endLine: ev.endLine }));
    assert.ok(source.content.trim());
    evidenceCount++;
  }
  for (const node of graph.nodes) {
    const source = await api('/' + graph.snapshotId + '/source?' + new URLSearchParams({
      filePath: node.filePath, startLine: node.startLine, endLine: node.endLine }));
    assert.ok(source.content.trim()); ranges++;
    if (node.entryPoint) {
      const trace = await api('/' + graph.snapshotId + '/trace?' + new URLSearchParams({ symbolKey: node.id, depth: 4 }));
      const used = new Set(trace.edges.flatMap(e => e.dataAccess ? [e.dataAccess.repositoryType] : []));
      assert.ok(trace.repositories.every(r => used.has(r.repositoryType)));
      assert.deepEqual(trace.dependencies, graph.dependencies); traces++;
    }
  }
  const counts = key => Object.fromEntries([...new Set(access.map(e => e.dataAccess[key]))]
    .map(value => [value, access.filter(e => e.dataAccess[key] === value).length]));
  const reasons = Object.fromEntries([...new Set(calls.map(e => e.reasonCode))]
    .map(value => [value, calls.filter(e => e.reasonCode === value).length]));
  report.samples[name] = { snapshotId: graph.snapshotId, nodes: graph.nodes.length, callEdges: calls.length,
    reasons, dataAccessSites: access.length, kinds: counts('kind'), operations: counts('operation'),
    evidenceCount, ranges, traces, repositories: graph.repositories, dependencies: graph.dependencies,
    dataAccess: access.map(e => ({ filePath: e.filePath, line: e.callLine, column: e.callColumn,
      expression: e.expression, reasonCode: e.reasonCode, target: e.target, ...e.dataAccess })) };
  if (name === 'spring-petclinic') {
    const baseline = JSON.parse(await readFile('docs/dependency-comparison-0.3.0.json', 'utf8')).comparison.after;
    assert.equal(graph.nodes.length, baseline.nodes);
    assert.equal(calls.length, baseline.callEdges);
    assert.deepEqual(reasons, baseline.reasons);
    assert.equal(graph.repositories.filter(r => r.status === 'BOUND').length, 3);
    assert.ok(access.some(e => e.dataAccess.kind === 'DERIVED_QUERY'));
    assert.ok(access.some(e => e.dataAccess.kind === 'DECLARED_QUERY'));
    assert.ok(access.some(e => e.dataAccess.kind === 'CRUD'));
    report.petclinicCallCountsUnchanged = true;
  }
  if (name === 'repository-demo') {
    assert.ok(access.some(e => e.dataAccess.queryLanguage === 'SQL'));
    assert.ok(access.some(e => e.dataAccess.status === 'UNSUPPORTED'));
  }
  console.log(name, JSON.stringify({ repositories: graph.repositories.length, dataAccess: access.length,
    kinds: counts('kind'), reasons, evidenceCount, ranges, traces }));
}
await mkdir('docs', { recursive: true });
await writeFile('docs/repository-validation-0.4.0.json', JSON.stringify(report, null, 2) + '\n');
