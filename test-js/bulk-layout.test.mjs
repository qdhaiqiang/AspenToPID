import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
const { arrange } = createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/bulk-layout.js');
const pos = { 'unit:a': { x: 0, y: 10 }, 'unit:b': { x: 80, y: 60 }, 'unit:c': { x: 200, y: 110 } };
const size = Object.fromEntries(Object.keys(pos).map(k => [k, { width: 40, height: 30 }]));
test('aligns and spaces only selected drawing coordinates', () => {
  assert.deepEqual(arrange(['a', 'b'], pos, size, 'align-top')['unit:b'], { x: 80, y: 10 });
  assert.deepEqual(arrange(['a', 'b', 'c'], pos, size, 'space-horizontal')['unit:b'], { x: 100, y: 60 });
  assert.deepEqual(pos['unit:b'], { x: 80, y: 60 });
});
test('rejects incomplete geometry and invalid spacing', () => {
  assert.throws(() => arrange(['a', 'missing'], pos, size, 'align-top'));
  assert.throws(() => arrange(['a', 'b'], pos, size, 'space-horizontal'));
  assert.throws(() => arrange(['a', 'a'], pos, size, 'align-top'));
});
