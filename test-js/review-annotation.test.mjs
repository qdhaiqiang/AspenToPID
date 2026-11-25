import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
const { annotationCell } = createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/drawing-tools.js');
test('review note stays an annotation and has no process endpoint', () => {
  const cell = annotationCell({ id: 'review-1', kind: 'polyline', points: [{ x: 1, y: 2 }, { x: 4, y: 5 }], note: '待核对' });
  assert.equal(cell.data.entityKind, 'annotation');
  assert.deepEqual(cell.source, { x: 1, y: 2 });
  assert.equal(cell.labels[0].attrs.label.text, '待核对');
});
