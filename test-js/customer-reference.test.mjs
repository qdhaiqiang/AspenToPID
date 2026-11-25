import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import diagram from '../src/cljs/aspen_to_pid/frontend/diagram.js';

test('独立客户参考图保留完整参考拓扑和待审核的塔图形', async () => {
  const book = JSON.parse(await readFile('fixtures/project/t101-reference-book.json', 'utf8'));
  assert.equal(book.book.sheets.length, 1);
  const {snapshot, description} = book.book.sheets[0];
  const model = snapshot.case;
  assert.equal(model.provenance.source_reference, 'sha256:70e660a6398b56d5f035f0ad50c4f993fc2c45bdd1e6ffb7031ef9b36a29d484');
  assert.deepEqual(model.units.map(u => u.id).sort(),
    ['C-101', 'E-101', 'E-102', 'P-101', 'PRODUCT-MANIFOLD', 'T-101', 'V-101', 'V-102', 'V-103'].sort());
  assert.equal(model.streams.length, 31);
  assert.match(model.engineering_basis.controls, /FIC-101/);
  assert.match(model.engineering_basis.controls, /XV-103A\/B\/C/);
  assert.match(description, /非间歇实测/);
  const symbol = snapshot.symbols.find(s => s.id === snapshot.mapping['distillation-column']);
  assert.equal(symbol.catalog.review_status, 'unreviewed');
  assert.equal(symbol.catalog.asset_version, 't101-reference-tower-v1');
  assert.equal(diagram.validGeometrySnapshot(symbol.shape, symbol.geometry_snapshot), true);
  assert.equal(symbol.geometry_snapshot.definition.paths.length, 44);
  assert.deepEqual(snapshot.label_offsets['stream:S-127'], {distance: 0.5, offset: 130});
});
