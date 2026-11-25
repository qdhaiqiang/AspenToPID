import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {createValidator} from '../scripts/case-validation.mjs';

test('客户默认流程保留真实运行来源并区分连续候选和单模块', async () => {
  const schema = JSON.parse(await readFile('schema/aspen-result.schema.json'));
  const model = JSON.parse(await readFile('fixtures/project/t101-continuous.json'));
  const result = createValidator(schema)(model);
  assert.equal(result.valid, true, result.errors.join('; '));
  assert.equal(model.provenance.origin, 'aspen-export');
  assert.equal(model.provenance.review_status, 'unreviewed');
  assert.match(model.provenance.source_reference, /^sha256:[a-f0-9]{64}$/);
  assert.deepEqual(model.components.map(c => c.id), ['C2H6O2', 'C6H14O2', 'C3H8O3']);
  assert.equal(model.units.length, 7);
  assert.equal(model.streams.length, 11);
  assert.ok(model.units.some(u => u.id === 'T101CONT'));
  for (const id of ['FEED','DIST','BOTTOM']) assert.ok(model.streams.some(s => s.id === id));
  assert.match(model.provenance.notes, /候选/);
  const single = JSON.parse(await readFile('fixtures/project/t101-single-module.json'));
  assert.deepEqual(single.units.map(u => u.id), ['T101CONT']);
  assert.deepEqual(single.streams.map(s => s.id), ['FEED', 'DIST', 'BOTTOM']);
});
