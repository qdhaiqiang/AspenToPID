import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import knowledge from '../src/cljs/aspen_to_pid/frontend/distillation-knowledge.js';
import generatedPack from '../src/cljs/aspen_to_pid/frontend/distillation-rules-v1.js';
import drawingBasis from '../src/cljs/aspen_to_pid/frontend/drawing-basis.js';

const examples = JSON.parse(await readFile('fixtures/knowledge/distillation-semantics.json', 'utf8'));
test('浏览器规则包和服务端使用同一份版本化规则', async () => {
  const source = JSON.parse(await readFile('resources/knowledge/distillation-rules-v1.json', 'utf8'));
  assert.deepEqual(generatedPack, source);
});
for (const example of examples) test(`精馏规则包：${example.id}`, () => {
  const model = {units: example.units};
  const before = structuredClone(model);
  assert.deepEqual(knowledge.check(model).map(item => item.code), example.expected);
  assert.deepEqual(model, before);
});
test('草稿绘图依据显示定位和修复建议', () => {
  const example = examples.find(item => item.id === 'reversed-and-contradictory-role');
  const result = drawingBasis.basis({case:{units:example.units,streams:[],simulation:{}},symbols:[],mapping:{}});
  assert.ok(result.unresolved.some(item => item.includes('E1/a') && item.includes('核对塔顶冷凝器气相进口')));
  assert.equal(result.knowledge_revision, 'distillation-semantics/1.0.0');
});
