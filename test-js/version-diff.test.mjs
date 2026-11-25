import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
const { compareSnapshots } = createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/version-diff.js');
test('compares stable IDs rather than array order and reports changes by sheet', () => {
  const page = units => ({ case: { units, streams: [] }, positions: {} });
  const a = { drawing_book: { sheets: [{ id: 'p1', snapshot: page([{ id: 'a', name: 'A' }, { id: 'b', name: 'B' }]) }] } };
  const b = { drawing_book: { sheets: [{ id: 'p1', snapshot: page([{ id: 'b', name: 'B' }, { id: 'a', name: 'A2' }]) }] } };
  assert.deepEqual(compareSnapshots(a, b), [{ sheet: 'p1', kind: 'unit', id: 'a', field: 'name', before: 'A', after: 'A2' }]);
  assert.deepEqual(compareSnapshots(a, a), []);
});

test('compares explicit branch junction identity and port changes', () => {
  const before = {case:{junctions:[{id:'j1',name:'原连接点',ports:[{id:'in',direction:'in'}],source:{origin:'unknown'}}]}};
  const after = {case:{junctions:[{id:'j1',name:'新连接点',ports:[{id:'in',direction:'out'}],source:{origin:'unknown'}}]}};
  const changes = compareSnapshots(before, after);
  assert.deepEqual(changes.map(x=>[x.kind,x.id,x.field]),[['junction','j1','name'],['junction','j1','ports']]);
});
