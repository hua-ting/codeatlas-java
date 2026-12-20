import assert from 'node:assert/strict';
import { writeFile } from 'node:fs/promises';
const base = (process.env.CODEATLAS_URL || 'http://127.0.0.1:18087') + '/api/v1/repositories';
async function api(path) {
  const response = await fetch(base + path);
  const value = await response.json(); assert.equal(response.status, 200, JSON.stringify(value)); return value;
}
const start = performance.now();
const items = [];
let offset = 0, diagnostics = [];
do {
  const page = await api('/snapshots?' + new URLSearchParams({ offset, limit: 5 }));
  items.push(...page.snapshots); diagnostics = page.diagnostics; offset = page.nextOffset;
  if (offset == null) assert.equal(items.length, page.total);
} while (offset != null);
const listingMs = Math.round(performance.now() - start);
assert.equal(new Set(items.map(s => s.snapshotId)).size, items.length);
for (let i = 1; i < items.length; i++) {
  const previous = items[i - 1], current = items[i];
  if (previous.createdAt == null) assert.equal(current.createdAt, null);
  if (previous.createdAt && current.createdAt) assert.ok(Date.parse(previous.createdAt) >= Date.parse(current.createdAt));
  if (previous.createdAt === current.createdAt) assert.ok(previous.snapshotId < current.snapshotId);
}
const checks = [];
for (const item of items) {
  const prefix = '/' + item.snapshotId;
  const graph = await api(prefix + '/graph');
  const files = await api(prefix + '/files');
  assert.equal(graph.repositoryName, item.repositoryName);
  assert.equal(graph.analyzerVersion, item.analyzerVersion);
  assert.equal(files.length, item.fileCount);
  assert.equal(graph.dependencies.length, item.dependencyCount);
  const method = graph.nodes.find(n => n.kind === 'METHOD');
  if (method) {
    const query = method.id.split('::').pop();
    const search = await api(prefix + '/symbols?' + new URLSearchParams({ query: query.slice(0, 200), kind: 'METHOD', limit: 100 }));
    assert.ok(search.symbols.some(s => s.id === method.id));
    const callers = await api(prefix + '/callers?' + new URLSearchParams({ symbolKey: method.id, depth: 4 }));
    assert.equal(callers.root.id, method.id);
    const source = await api(prefix + '/source?' + new URLSearchParams({ filePath: method.filePath, startLine: method.startLine, endLine: Math.min(method.endLine, method.startLine + 499) }));
    assert.ok(source.content.trim());
  }
  checks.push({ snapshotId: item.snapshotId, repositoryName: item.repositoryName, analyzerVersion: item.analyzerVersion,
    timeKnown: item.createdAt != null, sourceKnown: item.sourcePath != null, fileCount: item.fileCount, dependencyCount: item.dependencyCount,
    navigationChecked: !!method });
}
const report = { applicationVersion: '0.7.0', generatedUtc: new Date().toISOString(), snapshotCount: items.length, listingMs,
  diagnostics, snapshots: checks };
await writeFile('docs/history-api-validation-0.7.0.json', JSON.stringify(report, null, 2) + '\n');
console.log(JSON.stringify({ snapshots: items.length, listingMs, diagnostics, navigationChecks: checks.filter(c => c.navigationChecked).length }));
