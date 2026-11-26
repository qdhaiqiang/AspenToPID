/* A reviewable engineering candidate, not the topology of the Aspen block. */
const { mapT101 } = require('./aspen-t101-import.js');
const controlModel = require('./pfd-control-model.js');

const marker = '典型连续精馏候选（待确认）';
const basis = '用户授权的典型连续精馏候选，设备、端口、连接和控制均待工程师确认';
const assumed = () => ({ origin: 'assumption', source_reference: basis });
const endpoint = (unit_id, port_id) => ({ unit_id, port_id });
const port = (id, direction, side, offset = 0.5) => ({ id, direction, side, offset,
  field_provenance: { side: assumed(), offset: assumed() } });
// 名称保持为干净的设备/物流名，候选状态由图签“草稿 · 待工程审核”和字段来源表达，
// 不把“（候选）”写进名称，避免用户在图上逐台清除。
const unit = (id, name, type, ports) => ({ id, name, type, ports,
  field_provenance: { name: assumed(), type: assumed() } });
const stream = (id, name, from, to) => ({ id, name, from, to,
  temperature_k: null, pressure_pa_abs: null, mass_flow_kg_h: null, mass_fractions: null,
  field_provenance: { name: assumed(), from: assumed(), to: assumed() } });

// Fraction matching is only used where it uniquely identifies both sides.
// Equal or absent fractions do not establish component identity.
function componentsWithEvidence(model, run, reference) {
  const input = run.requested_input?.feed_composition;
  if (!Array.isArray(input)) return model.components;
  const records = model.components.map(component => {
    const fraction = model.streams.find(s => s.id === 'FEED')?.mass_fractions?.[component.id];
    const matches = input.filter(x => typeof x.mass_percent === 'number' && Number.isFinite(x.mass_percent) &&
      typeof fraction === 'number' && Math.abs(x.mass_percent / 100 - fraction) < 1e-9 &&
      typeof x.name === 'string' && x.name.trim() && x.name.length <= 200 &&
      (x.cas == null || typeof x.cas === 'string'));
    return { component, matches };
  });
  return records.map(({ component, matches }) => {
    const match = matches.length === 1 && records.filter(r => r.matches.includes(matches[0])).length === 1 ? matches[0] : null;
    if (!match) return component;
    const source_reference = `${reference} / requested_input/feed_composition 与 FEED 质量分数唯一匹配；身份待复核`;
    return { ...component, name: match.name, cas: match.cas || null,
      field_provenance: { name: { origin: 'calculation', source_reference }, cas: { origin: 'calculation', source_reference } } };
  });
}

function outputText(run) {
  const get = key => {
    const output = run?.aspen_outputs?.[key];
    return output && output.source === 'ASPEN_RADFRAC' && output.raw_unit === 'kW' &&
      typeof output.value === 'number' && Number.isFinite(output.value) ? `${output.value} kW` : '未提供';
  };
  const stages = run?.requested_input?.theoretical_stages;
  const stageText = Number.isInteger(stages) && stages > 0 && stages <= 10000 ? `${stages}` : '未提供';
  const sections = run?.requested_input?.column_hydraulics?.sections;
  const sectionText = Array.isArray(sections) ? sections.filter(s => Number.isInteger(s.stageFrom) && Number.isInteger(s.stageTo))
    .map(s => `${s.stageFrom}–${s.stageTo}级`).join('、').slice(0, 200) : '';
  return `Aspen RADFRAC 模块冷凝负荷 ${get('condenser_duty')}，再沸负荷 ${get('reboiler_duty')}；理论级 ${stageText}${sectionText ? `，输入填料段 ${sectionText}` : ''}。这些是模块数据，不证明候选设备选型或接管。`;
}

function canExpand(model) {
  if (!model || !['0.1.0','0.2.0'].includes(model.schema_version) || model.provenance?.origin !== 'aspen-export' ||
      model.units?.length !== 1 || model.units[0].id !== 'T101CONT' || model.units[0].type !== 'distillation-column' ||
      model.streams?.length !== 3) return false;
  const lookup = Object.fromEntries(model.streams.map(s => [s.id,s]));
  return lookup.FEED?.from == null && lookup.FEED?.to?.unit_id === 'T101CONT' &&
    lookup.DIST?.from?.unit_id === 'T101CONT' && lookup.DIST?.to == null &&
    lookup.BOTTOM?.from?.unit_id === 'T101CONT' && lookup.BOTTOM?.to == null;
}
function previous(entity, field) {
  const old = entity.field_provenance?.[field] || {};
  return { ...assumed(), original_json: old.original_json ?? JSON.stringify(entity[field]),
    original_origin: old.original_origin ?? old.origin ?? 'unknown',
    ...((old.original_source_reference ?? old.source_reference) ? {original_source_reference: old.original_source_reference ?? old.source_reference} : {}) };
}
function addBasis(existing, addition) {
  const combined = existing ? `${existing}\n${addition}` : addition;
  // Never truncate the user's existing engineering basis to fit the contract.
  return combined.length <= 2000 ? combined : existing;
}
// 自动编号只是可修改的候选位号，不代表已核实的工程位号；已有位号保持不变。
const candidateUnitTags = { 'CAND-FEED-TANK': 'V-101', 'CAND-FEED-PUMP': 'P-101', 'T101CONT': 'T-101',
  'CAND-CONDENSER': 'E-101', 'CAND-REFLUX-DRUM': 'V-102', 'CAND-REFLUX-PUMP': 'P-102', 'CAND-REBOILER': 'E-102' };
function assignCandidateTags(units, streams) {
  const tagProvenance = () => ({ origin: 'assumption', source_reference: `${basis}；自动编号位号，可在属性中修改` });
  for (const u of units) {
    if (u.tag == null && candidateUnitTags[u.id]) {
      u.tag = candidateUnitTags[u.id];
      u.field_provenance = { ...u.field_provenance, tag: tagProvenance() };
    }
  }
  const used = new Set(streams.map(s => s.tag).filter(Boolean));
  let seq = 101;
  for (const s of streams) {
    if (s.tag != null) continue;
    while (used.has(`S-${seq}`)) seq++;
    s.tag = `S-${seq}`; used.add(s.tag);
    s.field_provenance = { ...s.field_provenance, tag: tagProvenance() };
    seq++;
  }
  return { units, streams };
}
function expandSingle(model, run = null) {
  if (!canExpand(model)) throw new Error('仅能从 FEED、DIST、BOTTOM 对应的 T101CONT 单模块生成候选');
  const reference = model.provenance.source_reference;
  const measured = Object.fromEntries(model.streams.map(s => [s.id, s]));
  const keep = (id, from, to) => {
    const original=measured[id], next={ ...original, from, to,
      field_provenance: { ...original.field_provenance, from: previous(original,'from'), to: previous(original,'to') } };
    if (id === 'FEED' && original.boundary) { delete next.boundary; delete next.field_provenance.boundary; }
    if (!next.field_provenance.mass_fractions && run && reference)
      next.field_provenance.mass_fractions = { origin: 'aspen-export', source_reference: `${reference} / streams/${id}/components/*/mass_fraction` };
    return next;
  };
  const originalTower=model.units[0];
  const tower=unit('T101CONT', '连续精馏塔', 'distillation-column', [port('feed','in','left',0.54),port('reflux','in','right',0.25),port('boilup','in','left',0.82),port('top','out','top'),port('bottom','out','bottom')]);
  if (!originalTower.name.startsWith('Aspen RADFRAC 单块')) tower.name=originalTower.name;
  tower.field_provenance.name = tower.name === originalTower.name ? (originalTower.field_provenance?.name || {origin:'unknown'}) : previous(originalTower,'name');
  if (originalTower.tag != null) { tower.tag=originalTower.tag; if (originalTower.field_provenance?.tag) tower.field_provenance.tag=originalTower.field_provenance.tag; }
  if (originalTower.design_conditions) tower.design_conditions=structuredClone(originalTower.design_conditions);
  const units = [
    unit('CAND-FEED-TANK', '配液罐', 'vessel', [port('in','in','left'),port('out','out','right')]),
    unit('CAND-FEED-PUMP', '进料泵', 'pump', [port('in','in','left'),port('out','out','right')]),
    tower,
    unit('CAND-CONDENSER', '塔顶冷凝器', 'heat-exchanger', [port('in','in','bottom'),port('out','out','right')]),
    unit('CAND-REFLUX-DRUM', '回流罐', 'vessel', [port('in','in','left'),port('product','out','right'),port('reflux','out','bottom')]),
    unit('CAND-REFLUX-PUMP', '回流泵', 'pump', [port('in','in','top'),port('out','out','left')]),
    unit('CAND-REBOILER', '再沸器', 'heat-exchanger', [port('in','in','right',0.75),port('boilup','out','top'),port('bottoms','out','bottom')])
  ];
  const raw=stream('CAND-RAW','原料至配液罐',null,endpoint('CAND-FEED-TANK','in'));
  if (measured.FEED.boundary) { raw.boundary=structuredClone(measured.FEED.boundary); raw.field_provenance.boundary=previous(measured.FEED,'boundary'); }
  const streams = [
    raw,
    stream('CAND-FEED-SUCTION','配液罐至进料泵',endpoint('CAND-FEED-TANK','out'),endpoint('CAND-FEED-PUMP','in')),
    keep('FEED',endpoint('CAND-FEED-PUMP','out'),endpoint('T101CONT','feed')),
    stream('CAND-OVERHEAD','塔顶气相',endpoint('T101CONT','top'),endpoint('CAND-CONDENSER','in')),
    stream('CAND-CONDENSATE','冷凝液',endpoint('CAND-CONDENSER','out'),endpoint('CAND-REFLUX-DRUM','in')),
    keep('DIST',endpoint('CAND-REFLUX-DRUM','product'),null),
    stream('CAND-REFLUX-SUCTION','回流泵入口',endpoint('CAND-REFLUX-DRUM','reflux'),endpoint('CAND-REFLUX-PUMP','in')),
    stream('CAND-REFLUX','回流',endpoint('CAND-REFLUX-PUMP','out'),endpoint('T101CONT','reflux')),
    stream('CAND-BOTTOM-DRAW','塔底至再沸器',endpoint('T101CONT','bottom'),endpoint('CAND-REBOILER','in')),
    stream('CAND-BOILUP','再沸汽化返回',endpoint('CAND-REBOILER','boilup'),endpoint('T101CONT','boilup')),
    keep('BOTTOM',endpoint('CAND-REBOILER','bottoms'),null)
  ];
  assignCandidateTags(units, streams);
  const oldBasis=model.engineering_basis || {};
  return { ...model, title: `连续精馏工程候选（待确认） ${model.case_id}`,
    field_provenance: { ...model.field_provenance, title: previous(model,'title') },
    provenance: { ...model.provenance, review_status:'unreviewed', notes: `${marker}。${basis}。FEED、DIST、BOTTOM 沿用单模块数据及字段来源，不代表候选接管已确认；新增物流工况未编造。原始模块说明：${model.provenance.notes || '未填写'}` },
    components: run ? componentsWithEvidence(model, run, reference) : structuredClone(model.components), units, streams,
    engineering_basis: {
      ...oldBasis,
      controls: addBasis(oldBasis.controls,'进料、回流、液位及压力对象与物流绑定；进料与回流的控制关系为待审核候选，实际类型、测点、阀型、执行器及接点待确认。阀门轮廓采用内置客户图例（一）的截止阀图形。'),
      unresolved: addBasis(oldBasis.unresolved,`${outputText(run)} 位号、设备规格、端口、阀门、仪表、公用工程、控制逻辑均待确认；原料/产品的候选连接与 Aspen 单模块边界并非已核实的工程接管。`),
      layout_constraints: addBasis(oldBasis.layout_constraints,'阀门和仪表按候选物流绑定，图面位置随管线变化；实际安装位置及控制关系须工程确认。')
    }
  };
}
function buildCandidate(run, digest) { return expandSingle(mapT101(run,digest),run); }

// Annotations are editable drawing marks, not process or control connections.
function candidateDefaults(model) {
  if (!model?.provenance?.notes?.includes(marker) ||
      !['T101CONT','CAND-FEED-TANK','CAND-REFLUX-DRUM','CAND-REBOILER'].every(id => model.units?.some(u => u.id === id))) return null;
  const positions = {
    'boundary:in:CAND-RAW': {x:30,y:610}, 'unit:CAND-FEED-TANK': {x:270,y:530},
    'unit:CAND-FEED-PUMP': {x:520,y:530}, 'unit:T101CONT': {x:870,y:350},
    'unit:CAND-CONDENSER': {x:870,y:120}, 'unit:CAND-REFLUX-DRUM': {x:1300,y:90},
    'unit:CAND-REFLUX-PUMP': {x:1300,y:390}, 'unit:CAND-REBOILER': {x:570,y:830},
    'boundary:out:DIST': {x:1630,y:170}, 'boundary:out:BOTTOM': {x:1100,y:990}
  };
  const text = (id,x,y,value) => ({id,kind:'text',position:{x,y},text:value});
  const annotations = [
    text('candidate-notice',40,5,'连续精馏候选 · 设备、连线、阀门和仪表均待确认'),
    text('candidate-data-note',40,30,'FEED / DIST / BOTTOM 沿用单模块数据；其余工况待定')
  ];
  // These annotations describe the RADFRAC block, not measured duties or
  // physical internals of the proposed equipment. Missing source data stays blank.
  const unresolved=model.engineering_basis?.unresolved || '';
  const duty=unresolved.match(/Aspen RADFRAC 模块冷凝负荷 ([-+\d.eE]+) kW，再沸负荷 ([-+\d.eE]+) kW/);
  if (duty && duty.slice(1).every(n=>Number.isFinite(Number(n)))) {
    annotations.push(text('candidate-condenser-duty',1040,160,`Aspen 模块冷凝负荷 ${duty[1]} kW`));
    annotations.push(text('candidate-reboiler-duty',700,880,`Aspen 模块再沸负荷 ${duty[2]} kW`));
  }
  const column=unresolved.match(/理论级 (\d+)，输入填料段 ([\d–级、]+)/);
  if (column) annotations.push(text('candidate-column-basis',1638,700,`Aspen 输入：${column[1]} 理论级；填料段 ${column[2]}（图示待核）`));
  return { positions, routes: {}, label_offsets: {}, annotations, pid:controlModel.createCandidatePid(1) };
}
module.exports = { buildCandidate, canExpand, expandSingle, candidateDefaults, assignCandidateTags, marker };
