import assert from 'node:assert/strict';
import { readFile, writeFile, mkdir } from 'node:fs/promises';
import { execFileSync } from 'node:child_process';
const base = (process.env.CODEATLAS_URL || 'http://127.0.0.1:18087') + '/api/v1/repositories';
const dependencies = JSON.parse((await readFile('dependencies/petclinic-4.2.0/classpath.json', 'utf8')).replace(/^\uFEFF/, ''));
const baseline = JSON.parse(await readFile('docs/repository-validation-0.4.0.json', 'utf8'));
async function api(path, body) {
  const response = await fetch(base + path, body ? { method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body) } : {});
  const value = await response.json();
  assert.equal(response.status, 200, JSON.stringify(value));
  return value;
}
const counts = (items, key) => Object.fromEntries([...new Set(items.map(key))].sort().map(k => [k, items.filter(item => key(item) === k).length]));
const report = { analyzerVersion: '0.5.0', generatedUtc: new Date().toISOString(), samples: {} };
for (const [name, deps] of [['shop', []], ['resolution', []], ['gs-rest-service/complete', []],
  ['spring-petclinic', dependencies], ['repository-demo', dependencies], ['mybatis-demo', []], ['mybatis-jpetstore', []]]) {
  const { snapshotId } = await api('/analyze', { sourcePath: '../samples/' + name, dependencyPaths: deps });
  const graph = await api('/' + snapshotId + '/graph');
  assert.equal(graph.analyzerVersion, '0.5.0');
  const calls = graph.edges.filter(e => e.kind === 'CALLS');
  const mapped = calls.filter(e => e.mapperAccess);
  const repositories = calls.filter(e => e.dataAccess);
  const reasons = counts(calls, e => e.reasonCode);
  if (baseline.samples[name]) {
    assert.equal(calls.length, baseline.samples[name].callEdges);
    assert.deepEqual(reasons, baseline.samples[name].reasons);
    assert.equal(repositories.length, baseline.samples[name].dataAccessSites);
    assert.deepEqual(counts(repositories, e => e.dataAccess.kind), baseline.samples[name].kinds);
  }
  const refs = new Map();
  for (const edge of [...mapped, ...repositories]) {
    for (const ev of [...(edge.mapperAccess?.evidence || []), ...(edge.dataAccess?.evidence || [])]) refs.set(JSON.stringify(ev), ev);
  }
  for (const ev of refs.values()) {
    assert.ok(ev.endLine - ev.startLine < 500);
    const source = await api('/' + snapshotId + '/source?' + new URLSearchParams({
      filePath: ev.filePath, startLine: ev.startLine, endLine: ev.endLine }));
    assert.ok(source.content.trim());
    if (ev.kind === 'MAPPER_XML') assert.match(source.content, /<(select|insert|update|delete)\b/);
  }
  let traces = 0;
  for (const node of graph.nodes.filter(n => n.entryPoint)) {
    const trace = await api('/' + snapshotId + '/trace?' + new URLSearchParams({ symbolKey: node.id, depth: 4 }));
    assert.ok(trace.nodes.some(n => n.id === node.id));
    if (name === 'shop') {
      assert.equal(trace.edges.length, 4);
      assert.equal(trace.edges.filter(e => e.mapperAccess?.statementId === 'demo.StockMapper.decrease').length, 1);
    }
    traces++;
  }
  if (name === 'shop') {
    assert.equal(mapped.length, 1);
    assert.equal(mapped[0].mapperAccess.status, 'DECLARED');
    assert.match(mapped[0].mapperAccess.sqlText, /quantity >= #\{quantity\}/);
  }
  if (name === 'mybatis-demo') {
    assert.equal(mapped.length, 9);
    assert.deepEqual(counts(mapped, e => e.mapperAccess.status), { DECLARED: 4, UNSUPPORTED: 5 });
  }
  if (name === 'mybatis-jpetstore') assert.ok(mapped.some(e => e.mapperAccess.status === 'DECLARED'));
  report.samples[name] = { snapshotId, nodes: graph.nodes.length, callEdges: calls.length, reasons,
    repositoryDataAccess: repositories.length, mapperSites: mapped.length, statuses: counts(mapped, e => e.mapperAccess.status),
    evidenceReferences: refs.size, traces,
    diagnostics: graph.diagnostics.filter(d => d.startsWith('MAPPER_')),
    mapperCalls: mapped.map(e => ({ filePath: e.filePath, line: e.callLine, expression: e.expression,
      resolution: e.resolution, reasonCode: e.reasonCode, target: e.target, ...e.mapperAccess,
      ...(name === 'mybatis-jpetstore' ? { sqlText: undefined, xmlText: undefined } : {}) })) };
  if (name === 'mybatis-jpetstore') report.samples[name].sourceCommit = execFileSync('git', ['-C', 'samples/mybatis-jpetstore', 'rev-parse', 'HEAD'], { encoding: 'utf8' }).trim();
  console.log(name, JSON.stringify({ callEdges: calls.length, mapperSites: mapped.length,
    statuses: report.samples[name].statuses, repositoryDataAccess: repositories.length, evidenceReferences: refs.size, traces }));
}
await mkdir('docs', { recursive: true });
await writeFile('docs/mybatis-validation-0.5.0.json', JSON.stringify(report, null, 2) + '\n');
