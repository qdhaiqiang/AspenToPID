import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import { createRequire } from 'node:module';
import renderer from '../src/cljs/aspen_to_pid/frontend/pfd-symbol-renderer-v2.js';

const diagram = createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/diagram.js');

test('版本 2 将 filled 指定的子路径渲染为实心，其余与端口引线仍为描边', () => {
  const geometry = { height: 200, filled: [1],
    paths: [[[40,40],[104,40],[104,160],[40,160],[40,40]], [[58,86],[58,114],[90,100]]] };
  const unit = { name: '离心泵', tag: 'P-1' };
  const ports = [{ id: 'port:u:in', side: 'left', x: 0, y: 100, lead: [[0,100],[24,100],[24,100],[40,100]] },
    { id: 'port:u:out', side: 'right', x: 144, y: 100, lead: [[144,100],[120,100],[120,100],[104,100]] }];
  const out = renderer.symbolPresentationV2(unit, { color: '#ffffff' }, geometry, ports);
  assert.deepEqual(out.markup.map(p => p.selector), ['body', 'symbol', 'symbolFill', 'tag', 'label']);
  assert.equal(out.attrs.symbol.d,
    'M 40 40 L 104 40 L 104 160 L 40 160 L 40 40 M 0 100 L 24 100 L 24 100 L 40 100 M 144 100 L 120 100 L 120 100 L 104 100');
  assert.equal(out.attrs.symbol.fill, 'none');
  assert.equal(out.attrs.symbolFill.d, 'M 58 86 L 58 114 L 90 100 L 58 86', '实心子路径闭合');
  assert.equal(out.attrs.symbolFill.fill, '#173b57');
  assert.equal(out.attrs.symbolFill.stroke, 'none');
  assert.deepEqual(out.ports.items.map(p => p.args), [{ x: 0, y: 100 }, { x: 144, y: 100 }]);
});

test('没有 filled 时不产生实心路径，标记与版本 1 结构一致', () => {
  const geometry = { height: 200, paths: [[[40,40],[104,40],[104,160],[40,160],[40,40]]] };
  const out = renderer.symbolPresentationV2({ name: '容器' }, { color: '#ffffff' }, geometry, []);
  assert.deepEqual(out.markup.map(p => p.selector), ['body', 'symbol', 'tag', 'label']);
  assert.equal(out.attrs.symbolFill, undefined);
  assert.equal(out.attrs.tag.text, '');
});

test('filled 索引越界或重复视为无效几何', () => {
  const base = { schema_version: 'pfd-symbol-v1', shape: 'pfd-pump-generic',
    definition: { label: '泵', left: 42, right: 102, portMinY: 78, portMaxY: 122,
      paths: [[[42,70],[102,70],[102,130],[42,130],[42,70]], [[58,86],[58,114],[90,100],[58,86]]] } };
  assert.equal(diagram.validGeometrySnapshot('pfd-pump-generic', { ...base, definition: { ...base.definition, filled: [1] } }), true);
  assert.equal(diagram.validGeometrySnapshot('pfd-pump-generic', { ...base, definition: { ...base.definition, filled: [2] } }), false);
  assert.equal(diagram.validGeometrySnapshot('pfd-pump-generic', { ...base, definition: { ...base.definition, filled: [1, 1] } }), false);
  assert.equal(diagram.validGeometrySnapshot('pfd-pump-generic', { ...base, definition: { ...base.definition, filled: [0.5] } }), false);
});

test('版本 2 显示规则源码受摘要回归约束', async () => {
  const bytes = await readFile('src/cljs/aspen_to_pid/frontend/pfd-symbol-renderer-v2.js');
  assert.equal(createHash('sha256').update(bytes).digest('hex'), '9d5cbd5b572b7e6e73db59ab3908f0cecf171fd1abf5e1af466b7c5f84815f60');
});
