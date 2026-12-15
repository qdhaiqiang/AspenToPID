import test from 'node:test';
import assert from 'node:assert/strict';
import specLabel from '../src/cljs/aspen_to_pid/frontend/spec-label.js';
import rendererV2 from '../src/cljs/aspen_to_pid/frontend/pfd-symbol-renderer-v2.js';

const { specLabelText } = specLabel;

test('图面规格摘要按设备类型取已登记字段，留空不上图', () => {
  const column = { type: 'distillation-column', engineering_specs: {
    material: { value: 'S30408', source_reference: 'x' },
    tray_count: { value: 20, source_reference: 'x' },
    inner_diameter_mm: { value: 1200, source_reference: 'x' },
    weight_operating_kg: { value: 8000, source_reference: 'x' } } };
  assert.equal(specLabelText(column), '塔板数 20 块 · 内径 1200 mm · S30408');
  assert.equal(specLabelText({ type: 'pump', engineering_specs: {
    head_m: { value: 32, source_reference: 'x' }, motor_power_kw: { value: 5.5, source_reference: 'x' } } }), '扬程 32 m · 功率 5.5 kW');
  assert.equal(specLabelText({ type: 'heat-exchanger', engineering_specs: {
    heat_exchange_area_m2: { value: 25, source_reference: 'x' } } }), '换热面积 25 m²');
  assert.equal(specLabelText({ type: 'vessel', engineering_specs: {
    inner_diameter_mm: { value: 800, source_reference: 'x' } } }), '内径 800 mm');
  assert.equal(specLabelText({ type: 'other', engineering_specs: {
    volume_m3: { value: 2, source_reference: 'x' } } }), '容积 2 m³');
  assert.equal(specLabelText({ type: 'distillation-column' }), null);
  assert.equal(specLabelText({ type: 'pump', engineering_specs: {} }), null);
  assert.equal(specLabelText({ type: 'vessel', engineering_specs: { tray_count: { value: 5, source_reference: 'x' } } }), null);
});

test('v2 符号标签附带规格行，无规格保持原名', () => {
  const engineering = { height: 200, paths: [[[0, 0], [10, 0]]] };
  const portPositions = [];
  const symbol = { color: '#ffffff' };
  const withSpecs = rendererV2.symbolPresentationV2(
    { name: '连续精馏塔', tag: 'T-101', type: 'distillation-column',
      engineering_specs: { tray_count: { value: 20, source_reference: 'x' } } }, symbol, engineering, portPositions);
  assert.equal(withSpecs.label, '连续精馏塔\n塔板数 20 块');
  const plain = rendererV2.symbolPresentationV2(
    { name: '回流罐', tag: 'V-102', type: 'vessel' }, symbol, engineering, portPositions);
  assert.equal(plain.label, '回流罐');
});
