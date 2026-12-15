/* 绘图依据是草稿快照的只读投影，不是工程审批。 */
const REGISTRY_VERSION = '2026-11-19.3';
const { rendererFingerprint } = require('./symbol-fingerprint.js');
const predefinedGeometry = require('./pfd-symbols.js');
const { validGeometrySnapshot } = require('./diagram.js');
const distillationKnowledge = require('./distillation-knowledge.js');
const unitSymbols = require('./unit-symbols.js');
const registry = Object.freeze({
  'pfd-tower-profile': { kind: 'distillation-column', shape: 'pfd-column-profile', source: '参考 T-101 样图塔体外形自绘，内件与尺寸待定' },
  'pfd-hx-vertical': { kind: 'heat-exchanger', shape: 'pfd-exchanger-vertical', source: '按 ISO 10628 惯例自绘，待工程核对' },
  'pfd-vessel-horizontal': { kind: 'vessel', shape: 'pfd-vessel-horizontal', source: '内置客户图例（一）图形' },
  'pfd-pump-generic': { kind: 'pump', shape: 'pfd-pump-generic', source: '内置客户图例（一）图形' },
  'pfd-tower-tall': { kind: 'distillation-column', shape: 'pfd-column-tall', source: '参照 T-101 塔体轮廓自绘，内件与尺寸待定' },
  'pfd-heat': { kind: 'heat-exchanger', shape: 'pfd-exchanger', source: '参照 T-101 样图自绘，待工程审核' },
  'pfd-pump': { kind: 'pump', shape: 'pfd-pump', source: '参照 T-101 样图自绘，待工程审核' },
  'pfd-vessel': { kind: 'vessel', shape: 'pfd-vessel', source: '参照 T-101 样图自绘，待工程审核' },
  'other': { kind: 'other', shape: 'rect', source: 'P0 自绘示意，未经规范审核' }
});

function casFormatAndCheckDigit(value) {
  if (typeof value !== 'string' || !/^\d{2,7}-\d{2}-\d$/.test(value)) return false;
  const digits=value.replaceAll('-','');
  const sum=[...digits.slice(0,-1)].reverse().reduce((total,digit,index)=>total+Number(digit)*(index+1),0);
  return sum%10===Number(digits.at(-1));
}
function sourceMissing(item,field) {
  const pending=value=>typeof value!=='string' || !value.trim() || /待定|待确认|待核对|unknown|unverified/i.test(value);
  const source=item?.field_provenance?.[field];
  return pending(source?.origin) || pending(source?.source_reference);
}

function usageState(symbol) {
  const declaration = symbol?.catalog?.usage_declaration;
  if (declaration?.status !== 'project-allowed') return declaration?.status || 'unconfirmed';
  return declaration.covers?.renderer_fingerprint === rendererFingerprint ? 'project-allowed' : 'renderer-unverified';
}

function canonical(value) {
  if (Array.isArray(value)) return value.map(canonical);
  if (value && typeof value === 'object') return Object.fromEntries(Object.keys(value).sort().map(key => [key, canonical(value[key])]));
  return value;
}

// Free-text notes are editable snapshots. Flag stale values instead of silently
// rewriting the user's annotation or assuming it remains tied to module data.
function staleModuleNotes(model, annotations) {
  const module=model.candidate_scheme?.module_basis;
  if (!module) return [];
  const notes=new Map((annotations || []).filter(a=>a?.kind==='text').map(a=>[a.id,a.text || '']));
  const issues=[];
  for(const [id,field,label] of [['candidate-condenser-duty','condenser_duty_kw','冷凝负荷'],['candidate-reboiler-duty','reboiler_duty_kw','再沸负荷']]) {
    if (!notes.has(id)) continue;
    const match=notes.get(id).match(/模块(?:冷凝|再沸)负荷\s*([-+\d.eE]+)\s*kW/);
    if (!match || !Number.isFinite(module[field]?.value) || Number(match[1])!==module[field].value)
      issues.push(`模块${label}标注与结构化依据不一致，请核对或更新该标注。`);
  }
  if(notes.has('candidate-column-basis')) {
    const text=notes.get('candidate-column-basis'), stage=text.match(/[：:]\s*(\d+)\s*理论级/);
    let stale=!stage || Number(stage[1])!==module.theoretical_stages?.value;
    if(text.includes('填料段')) {
      const shown=[...text.matchAll(/(\d+)[–-](\d+)\s*级/g)].map(m=>[Number(m[1]),Number(m[2])]);
      const sections=module.packing_sections?.value;
      stale ||= !Array.isArray(sections) || !shown.length || shown.length>sections.length ||
        shown.some(([from,to],i)=>sections[i].stage_from!==from || sections[i].stage_to!==to) ||
        (shown.length<sections.length && !text.includes('完整分段见绘图依据'));
    }
    if(stale) issues.push('理论级或填料段标注与结构化依据不一致，请核对或更新该标注。');
  }
  return issues;
}

function basis(snapshot) {
  const model = snapshot.case;
  if (!model) throw new Error('请先加载工艺数据');
  const symbols = new Map((snapshot.symbols || []).map(s => [s.id, s]));
  const mapping = snapshot.mapping || {};
  const streams = model.streams || [];
  const warnings = [];
  warnings.push(...distillationKnowledge.check(model).map(finding => `${finding.entity}: ${finding.message}`));
  warnings.push(...staleModuleNotes(model, snapshot.annotations));
  if (model.candidate_scheme?.status === 'assumption')
    warnings.push('连续精馏方案及其物流绑定为待确认假设，请根据项目资料逐项核对设备、接管和控制。');
  if (model.candidate_scheme?.module_basis?.packing_sections?.value?.some(s=>s.stage_from>s.stage_to))
    warnings.push('Aspen 填料段起始级大于结束级，请核对原始输入；图面不会显示无效分段。');
  const collisions = (items, label) => {
    const groups = new Map();
    for (const item of items || []) {
      if (typeof item?.id !== 'string') continue;
      const key=item.id.toLowerCase();
      if (!groups.has(key)) groups.set(key, new Set());
      groups.get(key).add(item.id);
    }
    for (const ids of groups.values()) if (ids.size > 1)
      warnings.push(`${label} ID 仅大小写不同：${[...ids].sort().join('、')}；须核对身份`);
  };
  collisions(model.components,'组分'); collisions(model.units,'设备'); collisions(model.streams,'物流');
  for (const unit of model.units || []) collisions(unit.ports, `设备 ${unit.id} 的端口`);
  if (sourceMissing(model,'title')) warnings.push('案例名称：字段来源或依据待确认');
  for (const component of model.components || []) {
    for (const field of ['name',...(component.cas != null ? ['cas'] : [])])
      if (sourceMissing(component,field)) warnings.push(`${component.id}/${field}: 字段来源或依据待确认`);
    if (component.cas != null && !casFormatAndCheckDigit(component.cas))
      warnings.push(`${component.id}: CAS 号格式或校验位不正确，请核对来源；校验位不能证明物质身份`);
  }
  if (sourceMissing(model.simulation,'run_status')) warnings.push('模拟运行状态：字段来源或依据待确认');
  if (model.provenance?.origin === 'aspen-export') warnings.push('Aspen 运行状态由输入方声明，本软件未核对原始 Aspen 记录');
  if (['warning','not-converged','unknown'].includes(model.simulation?.run_status))
    warnings.push(`模拟运行状态为 ${model.simulation.run_status}，须核对源记录及结果适用性`);
  if (!model.simulation?.property_method?.trim()) warnings.push('物性方法待定，须核对来源与适用性');
  else if (sourceMissing(model.simulation,'property_method')) warnings.push('物性方法：字段来源或依据待确认');
  const equipment = (model.units || []).map(unit => {
    const selectedId=unitSymbols.symbolIdFor(model,unit,mapping);
    const selected=symbols.get(selectedId);
    const symbol=selected?.kind===unit.type ? selected : undefined;
    const registered = symbol && registry[symbol.id];
    // A reused identifier alone cannot certify a modified library entry.
    const frozenMatches = !symbol?.geometry_snapshot || (validGeometrySnapshot(symbol.shape, symbol.geometry_snapshot) &&
      JSON.stringify(canonical(symbol.geometry_snapshot.definition)) === JSON.stringify(canonical(predefinedGeometry[symbol.shape])));
    const same = !!(registered && symbol.kind === registered.kind && symbol.shape === registered.shape && symbol.source === registered.source && !symbol.path && frozenMatches);
    if (!same) warnings.push(`${unit.id}: 图例未登记或已修改，须重新核对来源、几何和端口`);
    else warnings.push(`${unit.id}: 图例未经工程审核，须核对用途、几何和端口`);
    if (symbol && predefinedGeometry[symbol.shape] && !symbol.geometry_snapshot)
      warnings.push(`${unit.id}: 预置图例矢量定义未固定，软件升级后须核对历史外形`);
    if (!unit.tag) warnings.push(`${unit.id}: 设备位号待定`);
    const traySource = unit.engineering_specs?.tray_count?.source_reference;
    if (typeof traySource === 'string' && traySource.includes('requested_input/theoretical_stages'))
      warnings.push(`${unit.id}: 塔板数的依据是 Aspen 理论级数，不能直接视为实际塔板数；请核对实际塔内件依据或清空该值。`);
    const ports = (unit.ports || []).map(port => {
      const side = port.direction === 'in' ? 'to' : 'from';
      const attached = streams.filter(s => s[side]?.unit_id === unit.id && s[side]?.port_id === port.id).map(s => s.id);
      const binding = port.symbol_binding;
      const anchor = symbol?.catalog?.port_definitions?.find(p => p.id === binding?.port_id);
      const bindingStatus = !binding ? 'unbound' :
        (symbol?.id === binding.symbol_id && anchor && anchor.direction === port.direction &&
         anchor.side === port.side && anchor.offset === port.offset ? 'matched' : 'mismatch');
      if (bindingStatus === 'unbound') warnings.push(`${unit.id}/${port.id}: 未绑定图例图面锚点，方位须人工核对`);
      if (bindingStatus === 'mismatch') warnings.push(`${unit.id}/${port.id}: 图例锚点绑定已失配，须重新选择并确认`);
      if (!attached.length) warnings.push(`${unit.id}/${port.id}: 端口未连接，用途待确认`);
      if (!port.side) warnings.push(`${unit.id}/${port.id}: 接口方位未提供；画布默认位置不代表工艺接管`);
      for (const field of ['service','phase','process_role']) if (port[field] != null && sourceMissing(port,field))
        warnings.push(`${unit.id}/${port.id}: ${field} 来源或依据待确认`);
      return { id: port.id, direction: port.direction, side: port.side || null, offset: port.offset ?? null,
        service: port.service || null, phase: port.phase || null, process_role: port.process_role || null, field_provenance: port.field_provenance || null,
        symbol_binding: binding || null, binding_status: bindingStatus, streams: attached };
    });
    const portLocations = new Map();
    for (const port of ports) {
      if (port.side == null || port.offset == null) continue;
      const location = `${port.side}/${port.offset}`;
      if (portLocations.has(location)) warnings.push(`${unit.id}: ${portLocations.get(location)} 与 ${port.id} 使用相同图面端口位置，须核对`);
      else portLocations.set(location, port.id);
    }
    if (unit.process_role != null && sourceMissing(unit,'process_role')) warnings.push(`${unit.id}: 工艺角色来源或依据待确认`);
    return { id: unit.id, tag: unit.tag || null, name: unit.name, type: unit.type, process_role: unit.process_role || null, design_conditions: unit.design_conditions || null, field_provenance: unit.field_provenance || null,
      symbol_selection: unitSymbols.bindingFor(model,unit.id) || {source:'type-default'},
      symbol: symbol ? { id: symbol.id, name: symbol.name, shape: symbol.shape, source: symbol.source,
        registry_match: same, geometry_frozen: !!symbol.geometry_snapshot, catalog: symbol.catalog || null, usage_state: usageState(symbol), review_status: 'unreviewed', intended_use: 'PFD 示意，待核对',
        license_and_distribution: same && symbol.id !== 'other' ? '参照用户样图自绘；对外使用权待确认' : '待确认',
        cad_binding: '待核对', ports: '图面锚点仅供绘图，实际接管及工程适用性待核对' } : null, ports };
  });
  const flow = streams.map(s => {
    if (!s.tag) warnings.push(`${s.id}: 物流位号待定`);
    if (s.temperature_k == null || s.pressure_pa_abs == null) warnings.push(`${s.id}: 温度或压力待定`);
    if (s.mass_flow_kg_h == null || s.mass_fractions == null) warnings.push(`${s.id}: 质量流量或组成待定，不得视为零`);
    return { id: s.id, tag: s.tag || null, name: s.name, from: s.from || null, to: s.to || null,
      temperature_k: s.temperature_k, pressure_pa_abs: s.pressure_pa_abs, mass_flow_kg_h: s.mass_flow_kg_h,
      mass_fractions: s.mass_fractions, field_provenance: s.field_provenance || null };
  });
  if (model.provenance?.origin === 'synthetic') {
    const {skipped} = require('./validation.js').checkSyntheticBalanceDetails(model);
    warnings.push(...skipped);
  }
  warnings.push('各字段来源未明确登记时，不能从案例来源推定为 Aspen 输出。');
  warnings.push('公用工程、控制意图及布局约束为人工说明，尚未建立完整结构化模型；本表不代表工程审核或正式绘图许可。');
  return { projection_version: '1', registry_version: REGISTRY_VERSION, knowledge_revision: distillationKnowledge.revision, title: model.title, field_provenance: model.field_provenance || null, components: model.components,
    case_id: model.case_id, provenance: model.provenance, simulation: model.simulation, candidate_scheme: model.candidate_scheme || null, engineering_basis: model.engineering_basis || null,
    equipment, streams: flow, unresolved: warnings };
}
module.exports = { basis, REGISTRY_VERSION };
