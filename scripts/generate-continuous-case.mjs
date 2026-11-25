import { writeFile } from 'node:fs/promises';

// 非 Aspen 结果：纯软件拓扑与质量守恒测试数据，不代表可运行的热力学工况。
const end = (unit_id, port_id) => ({ unit_id, port_id });
const unit = (id, tag, name, type, ins, outs) => ({ id, tag, name, type, ports: [
  ...ins.map(id => ({ id, direction: 'in' })), ...outs.map(id => ({ id, direction: 'out' }))
] });
const stream = (id, tag, name, from, to, mass_flow_kg_h, methanol) => ({
  id, tag, name, from, to, mass_flow_kg_h, temperature_k: null, pressure_pa_abs: null,
  mass_fractions: { methanol, water: 1 - methanol }
});
const sample = {
  schema_version: '0.1.0', case_id: 'continuous-methanol-water-demo', title: '连续精馏：甲醇 / 水（合成演示）',
  provenance: { origin: 'synthetic', review_status: 'unreviewed', source_reference: null,
    notes: '人为构造的质量守恒样例，不是 Aspen 输出；热力学、设备尺寸、仪表与工艺条件待定。' },
  simulation: { run_status: 'synthetic', property_method: null, aspen_version: null },
  components: [{ id: 'methanol', name: '甲醇', cas: '67-56-1' }, { id: 'water', name: '水', cas: '7732-18-5' }],
  units: [
    unit('column-01', 'T-101', '连续精馏塔', 'distillation-column', ['feed', 'reflux', 'boilup'], ['top', 'bottom']),
    unit('condenser-01', 'E-101', '塔顶冷凝器', 'heat-exchanger', ['in'], ['out']),
    unit('reflux-drum-01', 'V-101', '回流罐', 'vessel', ['in'], ['product', 'reflux']),
    unit('reflux-pump-01', 'P-101', '回流泵', 'pump', ['in'], ['out']),
    unit('reboiler-01', 'E-102', '再沸器', 'heat-exchanger', ['in'], ['boilup', 'bottoms'])
  ],
  streams: [
    stream('feed', 'S-101', '原料', null, end('column-01', 'feed'), 100, 0.5),
    stream('overhead', 'S-102', '塔顶气相', end('column-01', 'top'), end('condenser-01', 'in'), 100, 0.9),
    stream('condensate', 'S-103', '冷凝液', end('condenser-01', 'out'), end('reflux-drum-01', 'in'), 100, 0.9),
    stream('distillate', 'S-104', '塔顶产品', end('reflux-drum-01', 'product'), null, 50, 0.9),
    stream('reflux-in', 'S-105', '泵入口物流', end('reflux-drum-01', 'reflux'), end('reflux-pump-01', 'in'), 50, 0.9),
    stream('reflux', 'S-106', '回流', end('reflux-pump-01', 'out'), end('column-01', 'reflux'), 50, 0.9),
    stream('bottom-draw', 'S-107', '再沸器进料', end('column-01', 'bottom'), end('reboiler-01', 'in'), 100, 0.1),
    stream('boilup', 'S-108', '汽化返回', end('reboiler-01', 'boilup'), end('column-01', 'boilup'), 50, 0.1),
    stream('bottoms', 'S-109', '塔底产品', end('reboiler-01', 'bottoms'), null, 50, 0.1)
  ]
};
// 接口方位是示例数据的明确绘图约定，不由软件从物流名称猜测。
const portPlacement = {
  'column-01': { feed: ['left', 0.5], reflux: ['right', 0.3], boilup: ['left', 0.75], top: ['top', 0.5], bottom: ['bottom', 0.5] },
  'condenser-01': { in: ['bottom', 0.5], out: ['right', 0.5] },
  'reflux-drum-01': { in: ['left', 0.5], product: ['right', 0.5], reflux: ['bottom', 0.5] },
  'reflux-pump-01': { in: ['top', 0.5], out: ['left', 0.5] },
  'reboiler-01': { in: ['right', 0.75], boilup: ['top', 0.5], bottoms: ['bottom', 0.5] }
};
for (const item of sample.units) for (const port of item.ports) {
  const placement = portPlacement[item.id]?.[port.id];
  if (placement) [port.side, port.offset] = placement;
}
await writeFile('fixtures/synthetic/continuous-methanol-water-demo.json', `${JSON.stringify(sample, null, 2)}\n`);
