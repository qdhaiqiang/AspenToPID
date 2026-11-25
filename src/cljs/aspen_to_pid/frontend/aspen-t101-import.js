/* 限定旧工程 T101CONT 运行数据；端口映射来自旧项目建模脚本，需工程复核。 */
const { parseStrictJson } = require('./strict-json.js');
function mapT101(run, digest) {
  if (!/^[a-f0-9]{64}$/.test(digest)) throw new Error('源文件摘要无效');
  if (!/RADFRAC\s*\/\s*continuous/i.test(run.model || '') || run.status !== 'ASPEN_RUN_COMPLETED' ||
      run.validation?.passed !== true || run.validation?.apw_reopen_passed !== true || run.apw_reopen_validation?.passed !== true)
    throw new Error('仅接受历史记录声明运行与 APW 重开校验通过的连续 RADFRAC 结果');
  const names = ['FEED', 'DIST', 'BOTTOM'];
  if (!run.streams || Object.keys(run.streams).length !== 3 || !names.every(n => run.streams[n]))
    throw new Error('需要且仅支持 FEED、DIST、BOTTOM 三条已记录物流');
  const first = run.streams.FEED.components;
  if (!first || !Object.keys(first).length) throw new Error('缺少组分数据');
  const components = Object.keys(first);
  const validId = /^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$/;
  if (!validId.test(run.case_id || '') || !components.every(id => validId.test(id))) throw new Error('案例或组分 ID 不符合当前数据契约');
  const reference = `sha256:${digest}`;
  const stream = (name, from, to) => {
    const record = run.streams[name];
    if (!record.components || Object.keys(record.components).length !== components.length ||
        !components.every(id => Object.hasOwn(record.components, id))) throw new Error(`${name} 的组分清单不一致`);
    for (const key of ['temperature_c', 'pressure_pa', 'mass_flow_kg_h'])
      if (typeof record[key] !== 'number' || !Number.isFinite(record[key])) throw new Error(`${name} 缺少数值 ${key}`);
    const fractions = Object.fromEntries(components.map(id => [id, record.components[id].mass_fraction]));
    return { id: name, name, from, to, temperature_k: record.temperature_c + 273.15,
      pressure_pa_abs: record.pressure_pa, mass_flow_kg_h: record.mass_flow_kg_h, mass_fractions: fractions,
      field_provenance: {
        name: { origin: 'imported', source_reference: `${reference} / streams/${name}` },
        from: { origin: 'assumption', source_reference: '旧项目 T101CONT 建模脚本固定映射，须核对原始模型' },
        to: { origin: 'assumption', source_reference: '旧项目 T101CONT 建模脚本固定映射，须核对原始模型' },
        temperature_k: { origin: 'calculation', source_reference: `${reference} / streams/${name}/temperature_c + 273.15` },
        pressure_pa_abs: { origin: 'aspen-export', source_reference: `${reference} / streams/${name}/pressure_pa` },
        mass_flow_kg_h: { origin: 'aspen-export', source_reference: `${reference} / streams/${name}/mass_flow_kg_h` }
      } };
  };
  const ep = port => ({ unit_id: 'T101CONT', port_id: port });
  return { schema_version: '0.2.0', case_id: run.case_id, title: `历史 Aspen 单块模型 ${run.case_id}`,
    provenance: { origin: 'aspen-export', review_status: 'unreviewed', source_reference: reference,
      notes: `仅映射历史 T101CONT RADFRAC 单块与 FEED/DIST/BOTTOM；连接依据旧项目创建脚本而非运行结果中的拓扑，需复核。此单块图不是完整工程 PFD。历史校验状态未重新运行。历史纯度目标：${run.validation.purity_target_met === true ? '记录为达标' : run.validation.purity_target_met === false ? '记录为未达标' : '未知'}。` },
    simulation: { run_status: 'converged', property_method: run.property_method ?? null },
    components: components.map(id => ({ id, name: id, cas: null })),
    units: [{ id: 'T101CONT', name: 'Aspen RADFRAC 单块（工程设备映射待定）', type: 'distillation-column',
      field_provenance: { name: { origin: 'assumption', source_reference: '导入器描述性名称；工程设备映射待核对' } },
      ports: [{ id: 'F-IN', direction: 'in' }, { id: 'LD-OUT', direction: 'out' }, { id: 'B-OUT', direction: 'out' }] }],
    streams: [stream('FEED', null, ep('F-IN')), stream('DIST', ep('LD-OUT'), null), stream('BOTTOM', ep('B-OUT'), null)] };
}
module.exports = { mapT101 };

async function readT101File(file) {
  if (!file || file.size > 2 * 1024 * 1024) throw new Error('JSON 文件不能超过 2 MB');
  if (!globalThis.crypto?.subtle) throw new Error('浏览器无法计算源文件 SHA-256');
  const bytes = await file.arrayBuffer();
  if (bytes.byteLength > 2 * 1024 * 1024) throw new Error('JSON 文件不能超过 2 MB');
  const hash = await globalThis.crypto.subtle.digest('SHA-256', bytes);
  const digest = [...new Uint8Array(hash)].map(value => value.toString(16).padStart(2, '0')).join('');
  const run = parseStrictJson(new TextDecoder('utf-8', { fatal: true }).decode(bytes));
  return mapT101(run, digest);
}
module.exports.readT101File = readT101File;
