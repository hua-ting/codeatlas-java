import { readFile } from 'node:fs/promises';
import assert from 'node:assert/strict';
import test from 'node:test';
// Browser ES module: load its exact source without adding a Node package to the web assets.
const source = await readFile(new URL('../backend/src/main/resources/static/trace-model.js', import.meta.url), 'utf8');
const { summarizeCalls, filterCalls, reasonCode } = await import('data:text/javascript;base64,' + Buffer.from(source).toString('base64'));
const call = { source: 'A.run()', filePath: 'A.java', callLine: 4, callColumn: 10, kind: 'CALLS', reasonCode: 'JAVA_DECLARATION' };
test('one call site with declaration and candidates is counted once; columns distinguish adjacent calls', () => {
  const result = summarizeCalls([call, { ...call, reasonCode: 'SPRING_CANDIDATE' },
    { ...call, callColumn: 30 }, { ...call, kind: 'IMPLEMENTS' }]);
  assert.equal(result.siteCount, 2);
  assert.equal(result.calls.length, 3);
  assert.equal(result.reasons.get('JAVA_DECLARATION'), 2);
  assert.equal(result.reasons.get('SPRING_CANDIDATE'), 1);
});
test('reason filtering retains only matching call edges and handles old snapshots', () => {
  const legacy = { ...call, reasonCode: null };
  assert.equal(reasonCode(legacy), 'LEGACY_UNCLASSIFIED');
  assert.deepEqual(filterCalls([call, legacy], 'LEGACY_UNCLASSIFIED'), [legacy]);
  assert.deepEqual(filterCalls([call, { ...call, kind: 'IMPLEMENTS' }], ''), [call]);
  assert.equal(summarizeCalls([]).siteCount, 0);
});
test('chained calls sharing a start position remain distinct call sites', () => {
  const inner = { ...call, expression: 'owner.getPet()' };
  const outer = { ...call, expression: 'owner.getPet().getName()' };
  const candidate = { ...inner, reasonCode: 'SPRING_CANDIDATE' };
  assert.equal(summarizeCalls([inner, outer, candidate]).siteCount, 2);
});
