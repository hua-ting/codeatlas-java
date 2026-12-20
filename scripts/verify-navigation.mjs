import assert from 'node:assert/strict';
import { readFile, writeFile } from 'node:fs/promises';
import { execFileSync } from 'node:child_process';
const base = (process.env.CODEATLAS_URL || 'http://127.0.0.1:18087') + '/api/v1/repositories';
const dependencies = JSON.parse((await readFile('dependencies/petclinic-4.2.0/classpath.json', 'utf8')).replace(/^\uFEFF/, ''));
const baseline = JSON.parse(await readFile('docs/mybatis-validation-0.5.0.json', 'utf8'));
async function api(path, body) {
  const response = await fetch(base + path, body ? { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) } : {});
  const value = await response.json();
  assert.equal(response.status, 200, JSON.stringify(value));
  return value;
}
const counts = (items, key) => Object.fromEntries([...new Set(items.map(key))].sort().map(k => [k, items.filter(item => key(item) === k).length]));
const report = { analyzerVersion: '0.6.0', generatedUtc: new Date().toISOString(), samples: {} };
for (const [name, deps] of [['shop', []], ['resolution', []], ['gs-rest-service/complete', []], ['spring-petclinic', dependencies],
  ['repository-demo', dependencies], ['mybatis-demo', []], ['mybatis-jpetstore', []]]) {
  const { snapshotId } = await api('/analyze', { sourcePath: '../samples/' + name, dependencyPaths: deps });
  const graph = await api('/' + snapshotId + '/graph');
  assert.equal(graph.analyzerVersion, '0.6.0');
  const calls = graph.edges.filter(e => e.kind === 'CALLS');
  const previous = baseline.samples[name];
  assert.equal(calls.length, previous.callEdges);
  assert.deepEqual(counts(calls, e => e.reasonCode), previous.reasons);
  assert.equal(calls.filter(e => e.dataAccess).length, previous.repositoryDataAccess);
  assert.equal(calls.filter(e => e.mapperAccess).length, previous.mapperSites);
  assert.deepEqual(counts(calls.filter(e => e.mapperAccess), e => e.mapperAccess.status), previous.statuses);
  const serialized = new Set(calls.map(e => JSON.stringify(e)));
  const methods = graph.nodes.filter(n => n.kind === 'METHOD');
  let searchChecks = 0, entryPaths = 0, truncated = 0, reverseEdges = 0, evidenceChecks = 0, shopPathChecked = false;
  const examples = [];
  for (const node of methods) {
    // Search every indexed method by its full signature, preserving overloads.
    const query = node.id.split('::').pop();
    if (query.length <= 200) {
      const found = await api('/' + snapshotId + '/symbols?' + new URLSearchParams({ query, kind: 'METHOD', limit: 100 }));
      assert.ok(found.symbols.some(n => n.id === node.id));
      searchChecks++;
    }
    const result = await api('/' + snapshotId + '/callers?' + new URLSearchParams({ symbolKey: node.id, depth: 4 }));
    assert.equal(result.root.id, node.id);
    const ids = new Set(result.graph.nodes.map(n => n.id));
    assert.ok(ids.has(node.id));
    assert.ok(ids.size <= 200 && result.graph.edges.length <= 500);
    for (const edge of result.graph.edges) {
      assert.ok(serialized.has(JSON.stringify(edge)), 'Reverse traversal must preserve complete original evidence');
      assert.ok(ids.has(edge.source) && ids.has(edge.target));
    }
    for (const path of result.entryPaths) {
      assert.equal(path.entry.entryPoint, true);
      assert.ok(path.edges.length <= 4);
      let cursor = path.entry.id;
      for (const edge of path.edges) {
        assert.equal(edge.source, cursor);
        assert.ok(result.graph.edges.some(e => JSON.stringify(e) === JSON.stringify(edge)));
        cursor = edge.target;
      }
      assert.equal(cursor, node.id);
    }
    reverseEdges += result.graph.edges.length;
    entryPaths += result.entryPaths.length;
    truncated += Number(result.truncated);
    if (result.graph.edges.length && examples.length < 3) examples.push({ root: query, edges: result.graph.edges.length,
      entries: result.entryPaths.map(p => ({ entry: p.entry.id, steps: p.edges.length })), truncated: result.truncated });
    if (name === 'shop' && query === 'demo.StockMapper.decrease(long, int)') {
      assert.equal(result.graph.nodes.length, 3);
      assert.equal(result.graph.edges.length, 2);
      assert.equal(result.entryPaths.length, 1);
      assert.deepEqual(result.entryPaths[0].edges.map(e => e.resolution), ['INFERRED', 'RESOLVED']);
      assert.ok(result.graph.edges.some(e => e.mapperAccess?.status === 'DECLARED'));
      shopPathChecked = true;
    }
  }
  if (name === 'shop') assert.ok(shopPathChecked, 'Shop two-step path must be checked');
  // Regression: all HTTP forward traces and every semantic evidence location remain readable.
  for (const node of graph.nodes.filter(n => n.entryPoint)) {
    const trace = await api('/' + snapshotId + '/trace?' + new URLSearchParams({ symbolKey: node.id, depth: 4 }));
    assert.ok(trace.nodes.some(n => n.id === node.id));
    for (const edge of trace.edges) if (edge.kind === 'CALLS') assert.ok(serialized.has(JSON.stringify(edge)));
  }
  const refs = new Map();
  for (const edge of calls) for (const ev of [...(edge.dataAccess?.evidence || []), ...(edge.mapperAccess?.evidence || [])]) refs.set(JSON.stringify(ev), ev);
  for (const ev of refs.values()) {
    const source = await api('/' + snapshotId + '/source?' + new URLSearchParams({ filePath: ev.filePath, startLine: ev.startLine, endLine: ev.endLine }));
    assert.ok(source.content.trim()); evidenceChecks++;
  }
  report.samples[name] = { snapshotId, nodes: graph.nodes.length, callEdges: calls.length, reasons: counts(calls, e => e.reasonCode),
    repositoryDataAccess: calls.filter(e => e.dataAccess).length, mapperSites: calls.filter(e => e.mapperAccess).length,
    searchChecks, reverseChecks: methods.length, reverseEdges, entryPaths, truncated, evidenceChecks, examples };
  if (['spring-petclinic', 'mybatis-jpetstore', 'gs-rest-service/complete'].includes(name))
    report.samples[name].sourceCommit = execFileSync('git', ['-C', 'samples/' + name, 'rev-parse', 'HEAD'], { encoding: 'utf8' }).trim();
  console.log(name, JSON.stringify({ searchChecks, reverseChecks: methods.length, entryPaths, truncated }));
}
await writeFile('docs/navigation-validation-0.6.0.json', JSON.stringify(report, null, 2) + '\n');
