import { mkdir, writeFile } from 'node:fs/promises';

// 演示数据仅保证质量和组分守恒；温压不是经热力学或 Aspen 验证的工况。
const cases = [
  ['petrochemical-benzene-toluene', '石化：苯/甲苯分离', ['benzene', '苯', '71-43-2'], ['toluene', '甲苯', '108-88-3'], 0.50, 0.90, 0.10],
  ['petrochemical-propane-butane', '石化：丙烷/正丁烷分离', ['propane', '丙烷', '74-98-6'], ['n-butane', '正丁烷', '106-97-8'], 0.50, 0.80, 0.20],
  ['fine-methanol-water', '精细化工：甲醇/水分离', ['methanol', '甲醇', '67-56-1'], ['water', '水', '7732-18-5'], 0.50, 0.90, 0.10],
  ['fine-ethanol-water', '精细化工：乙醇/水分离', ['ethanol', '乙醇', '64-17-5'], ['water', '水', '7732-18-5'], 0.50, 0.75, 0.25]
];

await mkdir('fixtures/synthetic', { recursive: true });
for (const [id, title, a, b, feed, top, bottom] of cases) {
  const endpoint = (unit, port) => ({ unit_id: unit, port_id: port });
  const stream = (id, name, from, to, mass, fraction) => ({
    id, name, from, to, temperature_k: null, pressure_pa_abs: null,
    mass_flow_kg_h: mass, mass_fractions: { [a[0]]: fraction, [b[0]]: 1 - fraction }
  });
  const doc = {
    schema_version: '0.1.0', case_id: id, title,
    provenance: { origin: 'synthetic', review_status: 'unreviewed', source_reference: null, notes: '合成数据，仅验证质量平衡与软件流程；非 Aspen 计算或工程设计依据。' },
    simulation: { run_status: 'synthetic', property_method: null, aspen_version: null },
    components: [a, b].map(([id, name, cas]) => ({ id, name, cas })),
    units: [
      { id: 'column-01', name: '精馏塔', type: 'distillation-column', ports: [{ id: 'feed', direction: 'in' }, { id: 'top', direction: 'out' }, { id: 'bottom', direction: 'out' }] },
      { id: 'exchanger-01', name: '换热器（示意）', type: 'heat-exchanger', ports: [{ id: 'in', direction: 'in' }, { id: 'out', direction: 'out' }] },
      { id: 'pump-01', name: '泵（示意）', type: 'pump', ports: [{ id: 'in', direction: 'in' }, { id: 'out', direction: 'out' }] }
    ],
    streams: [
      stream('feed', '进料', null, endpoint('column-01', 'feed'), 100, feed),
      stream('distillate', '塔顶物流', endpoint('column-01', 'top'), endpoint('exchanger-01', 'in'), 50, top),
      stream('bottoms', '塔底产品', endpoint('column-01', 'bottom'), null, 50, bottom),
      stream('cooled', '换热后物流', endpoint('exchanger-01', 'out'), endpoint('pump-01', 'in'), 50, top),
      stream('product', '产品', endpoint('pump-01', 'out'), null, 50, top)
    ]
  };
  await writeFile(`fixtures/synthetic/${id}.json`, `${JSON.stringify(doc, null, 2)}\n`);
}
console.log(`已生成 ${cases.length} 个合成案例。`);
