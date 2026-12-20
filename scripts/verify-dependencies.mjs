import assert from 'node:assert/strict';
import { readFile, writeFile, mkdir } from 'node:fs/promises';
import { resolve } from 'node:path';
const base = process.env.CODEATLAS_URL || 'http://127.0.0.1:18087';
const prefix = base + '/api/v1/repositories';
async function api(path, body) {
  const response = await fetch(prefix + path, body ? { method: 'POST',
    headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) } : {});
  const json = await response.json();
  assert.equal(response.status, 200, JSON.stringify(json));
  return json;
}
async function analyze(sourcePath, dependencyPaths = []) {
  const { snapshotId } = await api('/analyze', { sourcePath, dependencyPaths });
  const graph = await api('/' + snapshotId + '/graph');
  assert.equal(graph.analyzerVersion, '0.3.0');
  return graph;
}
const site = e => JSON.stringify([e.filePath, e.callLine, e.callColumn, e.expression]);
function summarize(graph) {
  const calls = graph.edges.filter(e => e.kind === 'CALLS');
  const reasons = {};
  for (const edge of calls) reasons[edge.reasonCode] = (reasons[edge.reasonCode] || 0) + 1;
  return { snapshotId: graph.snapshotId, nodes: graph.nodes.length,
    callSites: new Set(calls.map(site)).size, callEdges: calls.length, reasons, dependencies: graph.dependencies };
}
async function verifyEvidence(graph) {
  const nodes = new Set(graph.nodes.map(n => n.id));
  let ranges = 0, traces = 0;
  for (const node of graph.nodes) {
    const query = new URLSearchParams({ filePath: node.filePath, startLine: node.startLine, endLine: node.endLine });
    const source = await api('/' + graph.snapshotId + '/source?' + query);
    assert.ok(source.content.length);
    ranges++;
    if (node.entryPoint) {
      const trace = await api('/' + graph.snapshotId + '/trace?' + new URLSearchParams({ symbolKey: node.id, depth: 4 }));
      assert.deepEqual(trace.dependencies, graph.dependencies);
      assert.ok(trace.nodes.some(n => n.id === node.id));
      traces++;
    }
  }
  for (const edge of graph.edges.filter(e => e.kind === 'CALLS')) {
    assert.ok(nodes.has(edge.source));
    if (edge.target) assert.ok(nodes.has(edge.target));
    assert.ok(edge.callColumn >= 1 && edge.callEndLine >= edge.callLine);
    assert.ok(edge.reasonCode);
    const source = await api('/' + graph.snapshotId + '/source?' + new URLSearchParams({
      filePath: edge.filePath, startLine: edge.callLine, endLine: edge.callEndLine }));
    assert.ok(source.content.replace(/\s/g, '').includes(edge.expression.replace(/\s/g, '')), edge.expression);
  }
  return { ranges, traces };
}
const report = { analyzerVersion: '0.3.0', generatedUtc: new Date().toISOString(), samples: {}, comparison: {} };
for (const name of ['shop', 'resolution', 'gs-rest-service/complete', 'spring-petclinic']) {
  const graph = await analyze('../samples/' + name);
  report.samples[name] = { ...summarize(graph), evidence: await verifyEvidence(graph) };
  console.log(name, JSON.stringify(report.samples[name]));
}
const demoPath = resolve('dependencies/demo/fixture-library.jar');
const demoBefore = await analyze('../samples/dependency-demo');
const demoAfter = await analyze('../samples/dependency-demo', [demoPath]);
assert.equal(demoBefore.edges[0].reasonCode, 'SYMBOL_NOT_FOUND');
assert.equal(demoAfter.edges[0].reasonCode, 'EXTERNAL_DECLARATION');
assert.ok(demoAfter.edges[0].declarationOrigin.startsWith('fixture-library.jar@'));
report.demo = { before: summarize(demoBefore), after: summarize(demoAfter) };
const paths = JSON.parse((await readFile('dependencies/petclinic-4.2.0/classpath.json', 'utf8')).replace(/^\uFEFF/, ''));
const before = await analyze('../samples/spring-petclinic');
const after = await analyze('../samples/spring-petclinic', paths);
assert.equal(after.dependencies.length, paths.length);
assert.equal(after.snapshotId, (await analyze('../samples/spring-petclinic', [...paths].reverse())).snapshotId);
const group = graph => {
  const map = new Map();
  for (const edge of graph.edges.filter(e => e.kind === 'CALLS')) {
    const key = site(edge);
    if (!map.has(key)) map.set(key, []);
    map.get(key).push(edge);
  }
  return map;
};
const oldSites = group(before), newSites = group(after);
assert.deepEqual([...oldSites.keys()].sort(), [...newSites.keys()].sort());
const evidence = edges => edges.map(e => ({ reason: e.reasonCode, signature: e.declaredSignature,
  origin: e.declarationOrigin, target: e.target?.split('::').pop() || null }));
const changes = [];
for (const [key, oldEdges] of oldSites) {
  const newEdges = newSites.get(key);
  if (JSON.stringify(evidence(oldEdges)) !== JSON.stringify(evidence(newEdges))) {
    const [file, line, column, expression] = JSON.parse(key);
    changes.push({ file, line, column, expression, before: evidence(oldEdges), after: evidence(newEdges) });
  }
}
report.comparison = { sampleCommit: '1a87d2987d2cb7bd4247859db286b068cad1c40c',
  dependencySelection: 'Compile API subset from Spring Boot 4.2.0 BOM; not a runnable application classpath',
  before: summarize(before), after: summarize(after), evidence: await verifyEvidence(after),
  changedSites: changes.length, changes };
await mkdir('backend/target/validation-0.3.0', { recursive: true });
await writeFile('backend/target/validation-0.3.0/petclinic-with-dependencies.json', JSON.stringify(after, null, 2) + '\n');
await writeFile('docs/dependency-comparison-0.3.0.json', JSON.stringify(report, null, 2) + '\n');
console.log('Petclinic comparison', JSON.stringify({ before: summarize(before).reasons,
  after: summarize(after).reasons, changedSites: changes.length }));
