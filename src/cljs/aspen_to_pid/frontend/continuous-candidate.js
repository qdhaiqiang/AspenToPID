/* A reviewable engineering candidate, not the topology of the Aspen block. */
const { mapT101 } = require('./aspen-t101-import.js');
const controlModel = require('./pfd-control-model.js');
const distillationKnowledge = require('./continuous-distillation-knowledge.js');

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
function componentsWithEvidence(model, run, reference, feedId = 'FEED') {
  const input = run.requested_input?.feed_composition;
  if (!Array.isArray(input)) return model.components;
  const records = model.components.map(component => {
    const fraction = model.streams.find(s => s.id === feedId)?.mass_fractions?.[component.id];
    const matches = input.filter(x => typeof x.mass_percent === 'number' && Number.isFinite(x.mass_percent) &&
      typeof fraction === 'number' && Math.abs(x.mass_percent / 100 - fraction) < 1e-9 &&
      typeof x.name === 'string' && x.name.trim() && x.name.length <= 200 &&
      (x.cas == null || typeof x.cas === 'string'));
    return { component, matches };
  });
  return records.map(({ component, matches }) => {
    const match = matches.length === 1 && records.filter(r => r.matches.includes(matches[0])).length === 1 ? matches[0] : null;
    if (!match) return component;
    const source_reference = `${reference} / requested_input/feed_composition 与 ${feedId} 质量分数唯一匹配；身份待复核`;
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

// Only keep module results when their unit and original source are explicit.
// These describe the Aspen block; they do not establish equipment design.
function moduleBasis(run, reference) {
  if (!run || typeof reference !== 'string' || !reference.trim()) return undefined;
  const result = {};
  const record = (value, path) => {
    const source_reference = `${reference} / ${path}`;
    return source_reference.length <= 500 ? {value, source_reference} : null;
  };
  for (const [key, output] of [['condenser_duty_kw','condenser_duty'], ['reboiler_duty_kw','reboiler_duty']]) {
    const item = run.aspen_outputs?.[output];
    if (item?.source === 'ASPEN_RADFRAC' && item.raw_unit === 'kW' && Number.isFinite(item.value) && Math.abs(item.value) <= 1e12) {
      const value = record(item.value, `aspen_outputs/${output}/value`);
      if (value) result[key] = value;
    }
  }
  const stages = run.requested_input?.theoretical_stages;
  if (Number.isInteger(stages) && stages >= 1 && stages <= 10000) {
    const value = record(stages, 'requested_input/theoretical_stages');
    if (value) result.theoretical_stages = value;
  }
  const sections = run.requested_input?.column_hydraulics?.sections;
  if (Array.isArray(sections) && sections.length <= 100 && sections.every(s =>
    Number.isInteger(s.stageFrom) && Number.isInteger(s.stageTo) && s.stageFrom >= 1 && s.stageTo <= 10000 && s.stageFrom <= s.stageTo)) {
    const value = record(sections.map(s => ({stage_from:s.stageFrom,stage_to:s.stageTo})), 'requested_input/column_hydraulics/sections');
    if (value) result.packing_sections = value;
  }
  return Object.keys(result).length ? result : undefined;
}

function canExpand(model) {
  return model?.provenance?.origin === 'aspen-export' && model?.units?.[0]?.id === 'T101CONT' &&
    canExpandSelection(model, {feed:'FEED',distillate:'DIST',bottoms:'BOTTOM'});
}
const generatedUnitIds = new Set(['CAND-FEED-TANK','CAND-FEED-PUMP','CAND-CONDENSER','CAND-REFLUX-DRUM','CAND-REFLUX-PUMP','CAND-REBOILER']);
const generatedStreamIds = new Set(['CAND-RAW','CAND-FEED-SUCTION','CAND-OVERHEAD','CAND-CONDENSATE','CAND-REFLUX-SUCTION','CAND-REFLUX','CAND-BOTTOM-DRAW','CAND-BOILUP']);
function canExpandSelection(model, selection) {
  if (!model || model.candidate_scheme || !['0.1.0','0.2.0'].includes(model.schema_version) || model.units?.length !== 1 ||
      model.units[0].type !== 'distillation-column' || generatedUnitIds.has(String(model.units[0].id).toUpperCase()) ||
      model.streams?.length !== 3 || !selection) return false;
  const {feed,distillate,bottoms} = selection;
  if (![feed,distillate,bottoms].every(id=>typeof id==='string' && id.length) ||
      new Set([feed,distillate,bottoms].map(id=>id.toUpperCase())).size !== 3 || [feed,distillate,bottoms].some(id=>generatedStreamIds.has(id.toUpperCase()))) return false;
  const column = model.units[0], lookup = Object.fromEntries(model.streams.map(s=>[s.id,s]));
  if (!Array.isArray(column.ports) || column.ports.length !== 3 || new Set(column.ports.map(p=>p.id)).size !== 3) return false;
  const attached = (stream, side, direction) => stream?.[side]?.unit_id === column.id &&
    column.ports?.some(p=>p.id===stream[side].port_id && p.direction===direction);
  const distinctPorts = new Set([lookup[feed]?.to?.port_id, lookup[distillate]?.from?.port_id, lookup[bottoms]?.from?.port_id]);
  return distinctPorts.size === 3 && lookup[feed]?.from == null && attached(lookup[feed],'to','in') &&
    attached(lookup[distillate],'from','out') && lookup[distillate]?.to == null &&
    attached(lookup[bottoms],'from','out') && lookup[bottoms]?.to == null;
}
function expansionProtection(model) {
  const ports = model?.units?.[0]?.ports || [];
  if (ports.some(port => Object.keys(port).some(key => !['id','direction'].includes(key))))
    return '原单模块端口已登记方位、用途或其他属性；候选会重建端口，当前无法可靠继承这些信息。请保留原图并手工核对端口后另建流程。';
  return null;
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
function assignCandidateTags(units, streams, columnId = 'T101CONT') {
  const tagProvenance = entity => ({
    ...(Object.hasOwn(entity, 'tag') || entity.field_provenance?.tag ? previous(entity, 'tag') : assumed()),
    source_reference: `${basis}；自动编号位号，可在属性中修改`
  });
  const usedUnits = new Set(units.map(u=>u.tag).filter(Boolean).map(tag=>tag.trim().toUpperCase()));
  for (const u of units) {
    const suggested = candidateUnitTags[u.id] || (u.id === columnId ? 'T-101' : null);
    if (u.tag == null && suggested) {
      let tag = suggested, suffix = 2;
      while (usedUnits.has(tag.toUpperCase())) tag = `${suggested}-${suffix++}`;
      const provenance = tagProvenance(u);
      u.tag = tag; usedUnits.add(tag.toUpperCase());
      u.field_provenance = { ...u.field_provenance, tag: provenance };
    }
  }
  const used = new Set(streams.map(s => s.tag).filter(Boolean).map(tag=>tag.trim().toUpperCase()));
  let seq = 101;
  for (const s of streams) {
    if (s.tag != null) continue;
    while (used.has(`S-${seq}`)) seq++;
    const provenance = tagProvenance(s);
    s.tag = `S-${seq}`; used.add(s.tag.toUpperCase());
    s.field_provenance = { ...s.field_provenance, tag: provenance };
    seq++;
  }
  return { units, streams };
}
function expandSelected(model, selection, run = null) {
  if (!canExpandSelection(model, selection)) throw new Error('请选择唯一塔单元及各不相同、方向正确的进料、塔顶和塔底边界物流。');
  const protection = expansionProtection(model);
  if (protection) throw new Error(protection);
  const {feed:feedId,distillate:distillateId,bottoms:bottomsId} = selection;
  const reference = model.provenance.source_reference;
  const measured = Object.fromEntries(model.streams.map(s => [s.id, s]));
  const keep = (id, from, to) => {
    const original=measured[id], next={ ...original, from, to,
      field_provenance: { ...original.field_provenance, from: previous(original,'from'), to: previous(original,'to') } };
    if (id === feedId && original.boundary) { delete next.boundary; delete next.field_provenance.boundary; }
    if (!next.field_provenance.mass_fractions && run && reference)
      next.field_provenance.mass_fractions = { origin: 'aspen-export', source_reference: `${reference} / streams/${id}/components/*/mass_fraction` };
    return next;
  };
  const originalTower=model.units[0];
  const tower=unit(originalTower.id, '连续精馏塔', 'distillation-column', [port('feed','in','left',0.54),port('reflux','in','right',0.25),port('boilup','in','left',0.82),port('top','out','top'),port('bottom','out','bottom')]);
  if (!originalTower.name.startsWith('Aspen RADFRAC 单块')) tower.name=originalTower.name;
  tower.field_provenance.name = tower.name === originalTower.name ? (originalTower.field_provenance?.name || {origin:'unknown'}) : previous(originalTower,'name');
  tower.field_provenance.type = previous(originalTower,'type');
  if (Object.hasOwn(originalTower,'tag')) tower.tag=originalTower.tag;
  if (originalTower.field_provenance?.tag) tower.field_provenance.tag=structuredClone(originalTower.field_provenance.tag);
  if (originalTower.process_role != null) {
    tower.process_role=originalTower.process_role;
    if (originalTower.field_provenance?.process_role)
      tower.field_provenance.process_role=structuredClone(originalTower.field_provenance.process_role);
  }
  if (originalTower.design_conditions) tower.design_conditions=structuredClone(originalTower.design_conditions);
  if (originalTower.engineering_specs) tower.engineering_specs=structuredClone(originalTower.engineering_specs);
  // 理论级数保留在绘图依据中；它不能直接作为实际塔板数。
  const units = distillationKnowledge.annotateCandidateUnits([
    unit('CAND-FEED-TANK', '配液罐', 'vessel', [port('in','in','left'),port('out','out','right')]),
    unit('CAND-FEED-PUMP', '进料泵', 'pump', [port('in','in','left'),port('out','out','right')]),
    tower,
    unit('CAND-CONDENSER', '塔顶冷凝器', 'heat-exchanger', [port('in','in','top'),port('out','out','bottom')]),
    unit('CAND-REFLUX-DRUM', '回流罐', 'vessel', [port('in','in','left'),port('product','out','right'),port('reflux','out','bottom')]),
    unit('CAND-REFLUX-PUMP', '回流泵', 'pump', [port('in','in','top'),port('out','out','left')]),
    unit('CAND-REBOILER', '再沸器', 'heat-exchanger', [port('in','in','right',0.75),port('boilup','out','top'),port('bottoms','out','bottom')])
  ], originalTower.id);
  const raw=stream('CAND-RAW','原料至配液罐',null,endpoint('CAND-FEED-TANK','in'));
  if (measured[feedId].boundary) { raw.boundary=structuredClone(measured[feedId].boundary); raw.field_provenance.boundary=previous(measured[feedId],'boundary'); }
  const streams = [
    raw,
    stream('CAND-FEED-SUCTION','配液罐至进料泵',endpoint('CAND-FEED-TANK','out'),endpoint('CAND-FEED-PUMP','in')),
    keep(feedId,endpoint('CAND-FEED-PUMP','out'),endpoint(tower.id,'feed')),
    stream('CAND-OVERHEAD','塔顶气相',endpoint(tower.id,'top'),endpoint('CAND-CONDENSER','in')),
    stream('CAND-CONDENSATE','冷凝液',endpoint('CAND-CONDENSER','out'),endpoint('CAND-REFLUX-DRUM','in')),
    keep(distillateId,endpoint('CAND-REFLUX-DRUM','product'),null),
    stream('CAND-REFLUX-SUCTION','回流泵入口',endpoint('CAND-REFLUX-DRUM','reflux'),endpoint('CAND-REFLUX-PUMP','in')),
    stream('CAND-REFLUX','回流',endpoint('CAND-REFLUX-PUMP','out'),endpoint(tower.id,'reflux')),
    stream('CAND-BOTTOM-DRAW','塔底至再沸器',endpoint(tower.id,'bottom'),endpoint('CAND-REBOILER','in')),
    stream('CAND-BOILUP','再沸汽化返回',endpoint('CAND-REBOILER','boilup'),endpoint(tower.id,'boilup')),
    keep(bottomsId,endpoint('CAND-REBOILER','bottoms'),null)
  ];
  assignCandidateTags(units, streams, tower.id);
  const oldBasis=model.engineering_basis || {};
  const notes = `${marker}。${basis}。${feedId}、${distillateId}、${bottomsId} 沿用单模块数据及字段来源，不代表候选接管已确认；新增物流工况未编造。原始模块说明：${model.provenance.notes || '未填写'}`;
  if (notes.length > 2000) throw new Error('原始模块说明过长，不能在保留全部原文的同时生成候选；请先另存原始说明。');
  const inputDescription = run ? outputText(run) : '单模块未提供可核对的冷凝负荷、再沸负荷及理论级数据。';
  const sourceBasis = moduleBasis(run, reference);
  return { ...model, title: `连续精馏工程候选（待确认） ${model.case_id}`,
    candidate_scheme: {id:'continuous-distillation',version:'1.0.0',status:'assumption',source_reference:basis,
      ...(sourceBasis ? {module_basis:sourceBasis} : {}),
      bindings:{column_id:tower.id,feed_stream_id:feedId,distillate_stream_id:distillateId,bottoms_stream_id:bottomsId}},
    field_provenance: { ...model.field_provenance, title: previous(model,'title'), candidate_scheme: assumed() },
    provenance: { ...model.provenance, review_status:'unreviewed', notes },
    components: run ? componentsWithEvidence(model, run, reference, feedId) : structuredClone(model.components), units, streams,
    engineering_basis: {
      ...oldBasis,
      controls: addBasis(oldBasis.controls,'进料、回流、液位及压力对象为待审核候选；进料流量、回流流量及回流罐液位至塔顶产品阀的控制关系为候选，实际类型、测点、阀型、执行器及接点待确认。阀门轮廓采用内置客户图例（一）的截止阀图形。'),
      unresolved: addBasis(oldBasis.unresolved,`${inputDescription} 位号、设备规格、端口、阀门、仪表、公用工程、控制逻辑均待确认；原料/产品的候选连接与原单模块边界并非已核实的工程接管。`),
      layout_constraints: addBasis(oldBasis.layout_constraints,'本候选冷凝器示意为塔顶气相从上方进入、冷凝物从下方流出，实际设备接管待确认；阀门和仪表按候选物流绑定，图面位置随管线变化。')
    }
  };
}
function expandSingle(model, run = null) {
  if (!canExpand(model)) throw new Error('仅能从 FEED、DIST、BOTTOM 对应的 T101CONT 单模块生成候选');
  return expandSelected(model, {feed:'FEED',distillate:'DIST',bottoms:'BOTTOM'}, run);
}
function buildCandidate(run, digest) { return expandSingle(mapT101(run,digest),run); }

// Study velocities and the liquid density are declared simulation inputs.
function studyLineSchedule(model) {
  const methanol=model.components.find(c=>c.cas==='67-56-1'), water=model.components.find(c=>c.cas==='7732-18-5');
  if (!methanol || !water || model.components.length!==2) return [];
  const units=new Map(model.units.map(u=>[u.id,u]));
  const candidates=[15,20,25,32,40,50,65,80,100,125,150,200,250,300,350,400,450,500,600];
  return model.streams.flatMap(s=>{
    const endpoints=[s.from,s.to].filter(Boolean);
    const phases=endpoints.map(p=>units.get(p.unit_id)?.ports.find(port=>port.id===p.port_id)?.phase);
    if (!phases.length || !phases.every(p=>p===phases[0]) || !['liquid','vapor'].includes(phases[0])) return [];
    const w=s.mass_fractions?.[methanol.id], m=s.mass_flow_kg_h;
    if (!Number.isFinite(w) || w<0 || w>1 || !Number.isFinite(m) || m<=0) return [];
    const gas=phases[0]==='vapor', suction=units.get(s.to?.unit_id)?.type==='pump';
    if (gas && !(s.temperature_k>0 && s.pressure_pa_abs>0)) return [];
    const rho=gas ? s.pressure_pa_abs/(8314.462618*s.temperature_k*(w/32.0419+(1-w)/18.0153)) : 780;
    const velocity=gas ? 12 : suction ? 0.8 : 1.1, q=m/rho/3600;
    const bore=1000*Math.sqrt(4*q/(Math.PI*velocity));
    const dn=candidates.find(d=>d>=bore);
    if (!dn) return [];
    return [{stream_id:s.id,fluid_code:gas?'MWV':'MWL',dn:String(dn),
      basis:'水力初估。'+(gas?'理想气体密度':'假设液体密度')+' '+rho.toFixed(3)+' kg/m³，净流量 '+m.toFixed(2)+
        ' kg/h，目标流速 '+velocity+' m/s，计算内径 '+bore.toFixed(1)+' mm。DN 就近向上选取，待查实际内径、循环量、压降、汽蚀余量和配管等级。'}];
  });
}
// Only the explicitly synthetic example gets an assumed control scheme. Resolve
// each binding from its topology and stop when any role is ambiguous.
const {proposeInterlocks, projectBasis} = require('./distillation-interlocks.js');
const pumpStations = require('./pump-station.js');
function syntheticControls(model) {
  if (model?.provenance?.origin !== 'synthetic' || model.provenance.review_status !== 'unreviewed') return null;
  const declaredServices=new Set((model.units || []).map(u=>u.process_role));
  const methanolStudy=model.components?.length===2 && ['67-56-1','7732-18-5'].every(cas=>model.components.some(c=>c.cas===cas))
    && ['feed-preheater','distillate-cooler','bottoms-cooler'].every(service=>declaredServices.has(service));
  // Historical saved study inputs predate the explicit exchanger service fields.
  if (!methanolStudy && model.case_id!=='methanol-water-30-99-simulation') return null;
  const towers = model.units?.filter(unit => unit.type === 'distillation-column') || [];
  if (towers.length !== 1 || !Array.isArray(model.streams)) return null;
  const column = towers[0].id, units = new Map(model.units.map(unit => [unit.id, unit]));
  const unique = predicate => {
    const matches = model.streams.filter(predicate);
    return matches.length === 1 ? matches[0] : null;
  };
  const feed = unique(s => s.to?.unit_id === column && s.to?.port_id === 'feed');
  const reflux = unique(s => s.to?.unit_id === column && s.to?.port_id === 'reflux');
  const overhead = unique(s => s.from?.unit_id === column && s.from?.port_id === 'top');
  const boilup = unique(s => s.to?.unit_id === column && s.to?.port_id === 'boilup' &&
    units.get(s.from?.unit_id)?.type === 'heat-exchanger');
  const distillate = unique(s => s.from?.port_id === 'product' && units.get(s.from?.unit_id)?.type === 'vessel');
  const bottoms = boilup && unique(s => s.from?.unit_id === boilup.from.unit_id && s.from?.port_id === 'bottoms');
  if (![feed, reflux, overhead, distillate, bottoms].every(Boolean)) return null;
  const condenser=overhead.to?.unit_id && units.get(overhead.to.unit_id)?.type==='heat-exchanger' ? overhead.to.unit_id : null;
  const exchangers=[];
  for (const [key,endpoint,role,label,heated,loop] of [
    ['preheat',feed.from,'feed-preheater','进料预热',true,102],
    ['distillate-cooling',distillate.to,'distillate-cooler','馏出液冷却',false,204],
    ['bottoms-cooling',bottoms.to,'bottoms-cooler','釜液冷却',false,301]
  ]) {
    const unit=units.get(endpoint?.unit_id);
    const outlet=unit && unique(s=>s.from?.unit_id===unit.id);
    if (unit?.type==='heat-exchanger' && unit.process_role===role && outlet)
      exchangers.push({key,unit:unit.id,outlet:outlet.id,label,heated,loop});
  }
  const pid=controlModel.createCandidatePid(1,{
    feed:feed.id,reflux:reflux.id,overhead:overhead.id,distillate:distillate.id,bottoms:bottoms.id,drum:distillate.from.unit_id});
  const pressure = pid.items.find(item=>item.id==='overhead-pic');
  pressure.pfd_anchor={distance:.64,offset:-115};
  const receiverLevel=pid.items.find(item=>item.id==='drum-lic');
  receiverLevel.equipment_anchor={...receiverLevel.equipment_anchor,side:'right',fraction:.6,dx:154,dy:-90};
  // Keep the reflux and reboiler circulations local. Reserve separate upper and
  // lower bands for their product coolers and room for utility fittings.
  const positions={};
  const place=(id,x,y)=>{ if (id) positions['unit:'+id]={x,y}; };
  place(column,1450,580);
  place(condenser,1648,310);
  place(distillate.from.unit_id,2210,392);
  if (units.get(reflux.from?.unit_id)?.type==='pump') place(reflux.from.unit_id,2210,732);
  place(boilup.from.unit_id,1180,1210);
  for (const service of exchangers) {
    if (service.key==='preheat') {
      place(service.unit,715,740);
      const suction=unique(s=>s.to?.unit_id===service.unit);
      if (units.get(suction?.from?.unit_id)?.type==='pump') {
        place(suction.from.unit_id,330,740);
        const inlet=unique(s=>!s.from && s.to?.unit_id===suction.from.unit_id);
        if (inlet) positions['boundary:in:'+inlet.id]={x:28,y:801};
      }
    } else {
      const y=service.key==='distillate-cooling' ? 392 : 1240;
      place(service.unit,2870,y);
      const product=model.streams.find(s=>s.id===service.outlet);
      if (!product.to) positions['boundary:out:'+product.id]={x:3435,y:y+61};
    }
  }
  const bottomCooler=exchangers.find(s=>s.key==='bottoms-cooling');
  const bottomInlet=bottomCooler && unique(s=>s.from?.unit_id===bottomCooler.unit);
  const bottomPump=units.get(bottomInlet?.to?.unit_id);
  const exportLine=bottomPump?.type==='pump' && unique(s=>s.from?.unit_id===bottomPump.id && !s.to);
  if (exportLine) {
    place(bottomPump.id,3195,1240);
    positions['boundary:out:'+exportLine.id]={x:3550,y:1301};
  }
  const tags=[...model.units,...model.streams].map(object=>object.tag);
  const reboiler=boilup.from.unit_id, drum=distillate.from.unit_id;
  const utilities=controlModel.addTypicalUtilities(pid,{condenser,reboiler,column,drum,exchangers,
    levelOutsideLoop:methanolStudy && positions["unit:"+reboiler]?.x<positions["unit:"+column]?.x,
    steamFlowCascade:methanolStudy,reservedTags:tags});
  for (const u of utilities.utilities) {
    if(u.kind==='relief') u.destination='RL-01 密闭泄放界区';
    if(u.id==='candidate-cws') u.tap={...u.tap,side:'right'};
    if(u.id==='candidate-cwr') u.tap={...u.tap,side:'left'};
  }
  const preheater=exchangers.find(s=>s.key==='preheat');
  const feedPump=preheater && unique(s=>s.to?.unit_id===preheater.unit)?.from?.unit_id;
  const refluxPump=reflux.from?.unit_id;
  const study=proposeInterlocks(utilities,{tower:column,drum,feed:feed.id,overhead:overhead.id,bottoms:bottoms.id,distillate:distillate.id,condenser,reboiler,tags,bottomPump:exportLine && bottomPump.id,
    feedPump:units.get(feedPump)?.type==='pump' && feedPump,refluxPump:units.get(refluxPump)?.type==='pump' && refluxPump});
  const withPumps=pumpStations.propose(model,study,[feedPump,refluxPump,exportLine && bottomPump.id],exportLine?{[bottomPump.id]:column}:{});
  return {positions,routes:{},label_offsets:{},annotations:[],pid:{...withPumps,lines:studyLineSchedule(model)}};
}

function projectConnections(model) {
  const historical=model?.provenance?.notes?.includes(marker) && model.units?.some(u=>u.id==='T101CONT');
  return distillationKnowledge.connections(model,historical);
}

function completeProjectDetails(model, pid, links=projectConnections(model)) {
  if (!links || pid?.schema_version!=='0.4.0') return pid;
  const stations=pumpStations.propose(model,pid,[links.feedPump,links.refluxPump],{},pumpStations.projectConfiguration);
  return proposeInterlocks(stations,{...links,tags:[...model.units,...model.streams].map(obj=>obj.tag),steamTripDistance:.35},projectBasis);
}

// Annotations describe the simulation input; pipe and instrument connections use model IDs.
// Only filter freshly constructed template objects. Never drop a saved relation.
function candidateDefaults(model) {
  const defaults = templateDefaults(model);
  const pid = defaults?.pid, profile = model?.engineering_basis?.review;
  if (!pid) return defaults;
  const notes = [model.engineering_basis?.utilities,model.engineering_basis?.controls].join(' ');
  // A negative statement may veto a template, never establish a positive design fact.
  const vetoWater = /仅用?空冷|只用空冷|不(?:用|采用|设置)冷却水/.test(notes);
  const example = model.provenance?.origin === 'synthetic' || model.candidate_scheme?.bindings?.column_id === 'T101CONT';
  if (!profile && !vetoWater && example) return defaults;
  // With an explicit inventory strategy, let the engineer add the chosen LIC
  // signal after topology review. Keep existing projects and safety actions intact.
  const inventory=profile?.professional?.inventory;
  if (inventory) {
    pid.signals=(pid.signals || []).filter(s=>s.source_id!=='drum-lic' &&
      !(inventory==='reflux' && s.source_id==='reflux-fic' && s.target_id==='reflux-valve'));
  }
  // A declared heating strategy must be previewed against existing instruments.
  // Discard an incompatible NEW interlock template as a whole, never edit its effects.
  const heat = profile?.professional?.heat;
  if (heat) {
    pid.signals = (pid.signals || []).filter(s => !['bottom-tic','steam-fic'].includes(s.source_id));
    if (heat === 'other') {
      const steam = new Set(['candidate-steam','candidate-condensate']);
      const incompatible = (pid.interlocks || []).filter(row =>
        steam.has(row.source_id) || row.effects.some(e => e.id === 'steam-shutdown'));
      const sensors = new Set(incompatible.map(row => row.sensor_id).filter(Boolean));
      if (pid.interlocks) pid.interlocks = pid.interlocks.filter(row => !incompatible.includes(row));
      if (pid.utilities) pid.utilities = pid.utilities.filter(u => !steam.has(u.id));
      pid.items = pid.items.filter(item => !sensors.has(item.id) &&
        !['utility:candidate-steam','utility:candidate-condensate'].includes(item.stream_id));
    }
  }
  const supply = pid.utilities?.find(u => u.id === 'candidate-cws');
  const overhead = pid.items.find(i => i.id === 'overhead-pic');
  const tower = model.streams.find(s => s.id === overhead?.stream_id)?.from?.unit_id;
  if (!supply) return defaults;
  // Explicit profiles require a preview and confirmation before adding pressure control.
  pid.signals = pid.signals.filter(s => s.id !== 'overhead-pressure-control');
  if (vetoWater || profile?.cooling !== 'water' || profile.tower !== tower) {
    const water = new Set(['candidate-cws','candidate-cwr']);
    pid.utilities = pid.utilities.filter(u => !water.has(u.id));
    pid.items = pid.items.filter(i => !['utility:candidate-cws','utility:candidate-cwr'].includes(i.stream_id));
    if (pid.interlocks) pid.interlocks = pid.interlocks.filter(i => !water.has(i.source_id));
  }
  return defaults;
}
function templateDefaults(model) {
  if (!model) return null;
  const links=projectConnections(model);
  if (!links) return syntheticControls(model);
  const scheme=model.candidate_scheme;
  const {tower:towerId}=links;
  const positions = {
    [`boundary:in:${links.raw}`]: {x:30,y:610}, [`unit:${links.tank}`]: {x:270,y:530},
    [`unit:${links.feedPump}`]: {x:520,y:530}, [`unit:${towerId}`]: {x:1060,y:350},
    [`unit:${links.condenser}`]: {x:1250,y:100}, [`unit:${links.drum}`]: {x:1530,y:310},
    [`unit:${links.refluxPump}`]: {x:1530,y:620}, [`unit:${links.reboiler}`]: {x:760,y:830},
    [`boundary:out:${links.distillate}`]: {x:2000,y:390}, [`boundary:out:${links.bottoms}`]: {x:1290,y:990}
  };
  const text = (id,x,y,value) => ({id,kind:'text',position:{x,y},text:value});
  const annotations = [
    text('candidate-notice',40,5,'连续精馏候选 · 设备、连线、阀门和仪表均待确认'),
    text('candidate-data-note',40,30,'所选进料、塔顶及塔底沿用单模块数据；其余工况待定')
  ];
  // These annotations describe the RADFRAC block, not measured duties or
  // physical internals of the proposed equipment. Missing source data stays blank.
  const module = scheme?.module_basis;
  if (scheme) {
    const moduleLabel=model.provenance?.origin === 'aspen-export' ? 'Aspen 模块' : '输入模块';
    const inputLabel=model.provenance?.origin === 'aspen-export' ? 'Aspen 输入' : '模块输入';
    if (Number.isFinite(module?.condenser_duty_kw?.value)) annotations.push(text('candidate-condenser-duty',1430,111,`${moduleLabel}冷凝负荷 ${module.condenser_duty_kw.value} kW`));
    if (Number.isFinite(module?.reboiler_duty_kw?.value)) annotations.push(text('candidate-reboiler-duty',460,1065,`${moduleLabel}再沸负荷 ${module.reboiler_duty_kw.value} kW`));
    const stages=module?.theoretical_stages?.value, sections=module?.packing_sections?.value;
    if (Number.isInteger(stages)) {
      const validSections=Array.isArray(sections) && sections.every(s=>Number.isInteger(s.stage_from) && Number.isInteger(s.stage_to) && s.stage_from<=s.stage_to);
      const shown=[];
      if (validSections) for (const s of sections) {
        const next=`${s.stage_from}–${s.stage_to}级`;
        if ([...shown,next].join('、').length>120) break;
        shown.push(next);
      }
      const sectionText=shown.length ? `；填料段 ${shown.join('、')}${shown.length<sections.length?'等（完整分段见绘图依据）':'（图示待核）'}` : '';
      annotations.push(text('candidate-column-basis',2012,700,`${inputLabel}：${stages} 理论级${sectionText}`));
    }
  } else {
    // Only historical T101 candidates rely on their old description text.
    const unresolved=model.engineering_basis?.unresolved || '';
    const duty=unresolved.match(/Aspen RADFRAC 模块冷凝负荷 ([-+\d.eE]+) kW，再沸负荷 ([-+\d.eE]+) kW/);
    if (duty && duty.slice(1).every(n=>Number.isFinite(Number(n)))) {
      annotations.push(text('candidate-condenser-duty',1430,111,`Aspen 模块冷凝负荷 ${duty[1]} kW`));
      annotations.push(text('candidate-reboiler-duty',460,1065,`Aspen 模块再沸负荷 ${duty[2]} kW`));
    }
    const column=unresolved.match(/理论级 (\d+)，输入填料段 ([\d–级、]+)/);
    if (column) annotations.push(text('candidate-column-basis',2012,700,`Aspen 输入：${column[1]} 理论级；填料段 ${column[2]}（图示待核）`));
  }
  const pid=controlModel.createCandidatePid(1,links);
  const utilities=controlModel.addTypicalUtilities(pid,{...links,column:towerId,bottomLevelDy:-38,
    reservedTags:[...model.units,...model.streams].map(object=>object.tag)});
  return {positions,routes:{},label_offsets:{},annotations,pid:completeProjectDetails(model,utilities,links)};
}
module.exports = { buildCandidate, canExpand, canExpandSelection, expansionProtection, expandSingle, expandSelected, candidateDefaults, completeProjectDetails, assignCandidateTags, marker };
