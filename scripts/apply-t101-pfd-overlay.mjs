// Apply only an explicitly supplied run overlay to its matching converted single-block case.
import {readFile, writeFile} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import {createValidator} from './case-validation.mjs';
const [input, overlayPath, output, material] = process.argv.slice(2);
if (!input || !overlayPath || !output) {
  console.error('用法：node scripts/apply-t101-pfd-overlay.mjs 契约.json 运行映射.json 输出.json [主要物料名称]'); process.exit(2);
}
try {
  const model = JSON.parse(await readFile(input, 'utf8'));
  const bytes = await readFile(overlayPath);
  const overlay = JSON.parse(bytes.toString('utf8'));
  if (overlay.schema !== 'T101-PFD-RUN-OVERLAY-1.0' || model.units?.length !== 1 || model.units[0].id !== 'T101CONT' || model.streams?.length !== 3)
    throw Error('仅支持明确的 T101CONT 单块案例及其运行映射');
  const entries = Object.entries(overlay.stream_mapping || {});
  if (entries.length !== 3 || new Set(entries.map(([, entry]) => entry.aspen_stream)).size !== 3)
    throw Error('映射必须一对一包含三条物流');
  if (material !== undefined && (!material.trim() || material.length > 30 || /[\r\n]/.test(material))) throw Error('主要物料名称无效');
  const names = material ? {FEED: `含${material}进料`, DIST: `含${material}馏出液`, BOTTOM: `含${material}塔底液`} :
    {FEED: '塔进料', DIST: '馏出产品', BOTTOM: '塔底物流'};
  const digest = createHash('sha256').update(bytes).digest('hex');
  for (const [tag, entry] of entries) {
    const stream = model.streams.find(s => s.id === entry.aspen_stream), value = entry.values;
    if (!stream || !names[stream.id] || !/^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$/.test(tag) || !value ||
        stream.mass_flow_kg_h !== value.mass_flow_kg_h || stream.temperature_k !== value.temperature_c + 273.15 ||
        stream.pressure_pa_abs !== value.pressure_pa || !value.components ||
        Object.keys(value.components).length !== Object.keys(stream.mass_fractions || {}).length ||
        !Object.entries(value.components).every(([key, component]) => stream.mass_fractions[key] === component.mass_fraction))
      throw Error(`物流 ${entry.aspen_stream || tag} 与运行映射数据不一致`);
    stream.tag = tag;
    stream.name = names[stream.id];
    stream.field_provenance ||= {};
    stream.field_provenance.tag = {origin: 'imported', source_reference: `sha256:${digest} / stream_mapping/${tag}/aspen_stream`};
    stream.field_provenance.name = {origin: 'manual', source_reference: `运行物流 ${stream.id} 的中文描述${material ? `，用户提供主要物料名称：${material}` : ""}；编号来源 sha256:${digest}；待工程复核`};
  }
  model.provenance.notes += ` 按用户提供运行映射 sha256:${digest} 添加参考物流编号；连续单块边界来源与去向待定，参考图设备连接不自动适用。`;
  const schema = JSON.parse(await readFile(new URL('../schema/aspen-result.schema.json', import.meta.url), 'utf8'));
  const validation = createValidator(schema)(model);
  if (!validation.valid) throw Error(`结果不符合契约：${validation.errors.join('；')}`);
  await writeFile(output, JSON.stringify(model, null, 2) + '\n', {flag:'wx'});
  console.log(`已生成带参考物流号的契约：${output}\n映射来源 sha256:${digest}`);
} catch (error) { console.error(`未生成：${error.message}`); process.exit(1); }
