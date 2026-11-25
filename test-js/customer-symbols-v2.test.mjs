import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import catalog from '../src/cljs/aspen_to_pid/frontend/customer-symbols-v2.js';
import diagram from '../src/cljs/aspen_to_pid/frontend/diagram.js';
import vector from '../src/cljs/aspen_to_pid/frontend/customer-vector.js';

const symbol = name => catalog.symbols.find(s => s.name === name);

test('客户图例并集合并相同图形，保留来源及具名设备的散图元', () => {
  assert.equal(catalog.omitted.length, 0);
  assert.equal(catalog.symbols.length, 143);
  assert.deepEqual(symbol('截止阀').sources.map(s => s.file), [1, 2]);
  assert.ok(symbol('卧式容器').sources[0].handles.length > 0);
  assert.ok(symbol('安全阀').geometry.elements.length > 1);
  assert.equal(symbol('电动机').geometry.elements.find(e => e.kind === 'text').text, 'M');
  assert.ok(catalog.symbols.every(s => vector.validCustomerVectorSnapshot(s.geometry)));
  const ids = catalog.symbols.map(s => s.id);
  assert.equal(new Set(ids).size, ids.length);
});

test('客户图例保留填充、遮罩、红色箭头及可填写文字，不执行原始 SVG', () => {
  assert.ok(catalog.symbols.some(s => s.geometry.elements.some(e => e.fill === 'paper')));
  assert.ok(catalog.symbols.some(s => s.geometry.elements.some(e => e.fill === 'ink')));
  assert.ok(catalog.symbols.some(s => s.geometry.elements.some(e => e.source_color === '#ff0000')));
  const instrument = structuredClone(symbol('就地仪表').geometry);
  instrument.elements.find(e => e.field === '仪表功能').text = 'FT';
  assert.equal(vector.customerVectorPrimitives(instrument).find(e => e.attrs.text === 'FT').tagName, 'text');
  const bad = structuredClone(instrument);
  bad.elements.find(e => e.kind === 'path').d = '<script>alert(1)</script>';
  assert.equal(vector.validCustomerVectorSnapshot(bad), false);
  assert.throws(() => vector.customerVectorPrimitives(bad), /无效/);
});

test('已有图面端口使用虚线连接到相交轮廓，不猜测无交点的接管', () => {
  const graphic = symbol('固定管板式列管换热器').geometry;
  const leads = vector.customerVectorLeads(graphic, [
    { side:'bottom', x:72, y:74 }, { side:'right', x:144, y:37 }, { side:'bottom', x:1, y:74 }
  ]);
  assert.match(leads, /M 72 74 L 72 52\.0588/);
  assert.match(leads, /M 144 37 L 136 37/);
  assert.doesNotMatch(leads, /M 1 74/);
});

test('映射后的客户设备图形进入画布且保留工艺端口和物流身份', async () => {
  const data = JSON.parse(await readFile('fixtures/synthetic/fine-methanol-water.json', 'utf8'));
  const symbols = [
    { id: 'tower', kind: 'distillation-column', shape: 'rect', color: '#ffffff' },
    { id: 'heat', kind: 'heat-exchanger', shape: 'customer-vector', color: '#ffffff', vector_snapshot: symbol('固定管板式列管换热器').geometry },
    { id: 'pump', kind: 'pump', shape: 'ellipse', color: '#ffffff' }
  ];
  const graph = await diagram.layoutDiagram(data, symbols, { 'distillation-column': 'tower', 'heat-exchanger': 'heat', pump: 'pump' });
  const node = graph.nodes.find(n => n.id === 'unit:exchanger-01');
  assert.ok(node.markup.filter(part => part.selector.startsWith('vector')).length > 1);
  assert.equal(node.attrs.body.stroke, 'none');
  assert.equal(graph.edges.find(e => e.id === 'stream:cooled').source.port, 'port:exchanger-01:out');
  const withBottomPort = structuredClone(data);
  withBottomPort.units.find(u => u.id === 'exchanger-01').ports.push({id: 'bottom', direction: 'out', side: 'bottom'});
  const graphWithBottomPort = await diagram.layoutDiagram(withBottomPort, symbols, { 'distillation-column': 'tower', 'heat-exchanger': 'heat', pump: 'pump' });
  assert.equal(graphWithBottomPort.nodes.find(n => n.id === 'unit:exchanger-01').attrs.label.textAnchor, 'start');
});
