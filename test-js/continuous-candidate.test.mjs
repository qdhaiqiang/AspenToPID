import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import candidate from '../src/cljs/aspen_to_pid/frontend/continuous-candidate.js';
import importer from '../src/cljs/aspen_to_pid/frontend/aspen-t101-import.js';
import validation from '../src/cljs/aspen_to_pid/frontend/validation.js';

const value = (flow,temp,parts) => ({mass_flow_kg_h:flow,temperature_c:temp,pressure_pa:500,
  components:Object.fromEntries(Object.entries(parts).map(([id,mass_fraction])=>[id,{mass_fraction}]))});
const run = {case_id:'TEST-CONT',model:'RADFRAC / continuous',status:'ASPEN_RUN_COMPLETED',property_method:'NRTL',
  validation:{passed:true,apw_reopen_passed:true},apw_reopen_validation:{passed:true},
  requested_input:{theoretical_stages:20,feed_composition:[{name:'组分甲',cas:'1',mass_percent:20},{name:'组分乙',cas:'2',mass_percent:80}]},
  aspen_outputs:{condenser_duty:{value:-12,raw_unit:'kW',source:'ASPEN_RADFRAC'},reboiler_duty:{value:15,raw_unit:'kW',source:'ASPEN_RADFRAC'}},
  streams:{FEED:value(100,25,{A:.2,B:.8}),DIST:value(80,60,{A:0,B:1}),BOTTOM:value(20,100,{A:1,B:0})}};
const digest='a'.repeat(64);

test('甲醇水模拟案例生成绑定真实物流的可编辑控制候选，拓扑歧义时停止',async()=>{
  const model=JSON.parse(await readFile('fixtures/synthetic/methanol-water-30-99-simulation.json','utf8'));
  const defaults=candidate.candidateDefaults(model), items=defaults.pid.items;
  assert.equal(items.length,40);
  assert.equal(defaults.pid.lines.length,model.streams.length);
  assert.match(defaults.pid.lines.find(s=>s.stream_id==='overhead').basis,/理想气体/);
  assert.equal(defaults.pid.lines.find(s=>s.stream_id==='overhead').fluid_code,'MWV');
  assert.deepEqual(defaults.pid.pump_stations.map(station=>station.unit_id),['feed-pump-01','reflux-pump-01','bottom-pump-01']);
  assert.ok(defaults.pid.interlocks.filter(row=>row.source_kind!=='manual').every(row=>items.some(item=>item.id===row.sensor_id)));
  assert.equal(defaults.pid.interlocks.length,5);
  assert.equal(defaults.pid.interlocks[0].effects.length,3);
  assert.ok(defaults.pid.interlocks.every(row=>row.effects.every(e=>e.kind==='valve'
    ? items.some(i=>i.id===e.id && i.kind==='valve') : model.units.some(u=>u.id===e.id && u.type==='pump'))));
  assert.equal(defaults.pid.signals.length,10);
  assert.equal(defaults.pid.schema_version,'0.4.0');
  assert.deepEqual(defaults.pid.utilities.map(u=>[u.fluid_code,u.unit_id,u.direction]),[
    ['CWS','condenser-01','supply'],['CWR','condenser-01','return'],
    ['STM','reboiler-01','supply'],['COND','reboiler-01','return'],
    ['PSV','column-01','return'],['PSV','reflux-drum-01','return'],
    ['STM','feed-heater-01','supply'],['COND','feed-heater-01','return'],
    ['CWS','product-cooler-01','supply'],['CWR','product-cooler-01','return'],
    ['CWS','bottom-cooler-01','supply'],['CWR','bottom-cooler-01','return']]);
  const tags=[...items,...defaults.pid.utilities.filter(u=>u.kind==='relief')].map(item=>item.tag);
  assert.ok(tags.every(Boolean)); assert.equal(new Set(tags).size,tags.length);
  const byId=new Map(items.map(i=>[i.id,i]));
  for(const signal of defaults.pid.signals) {
    const sensor=byId.get(signal.source_id),valve=byId.get(signal.target_id);
    assert.equal(sensor.kind,'instrument');
    if (signal.details?.target_terminal==='RSP') {
      assert.equal(valve.kind,'instrument');
      assert.deepEqual([sensor.tag,valve.tag],['TIC-103','FIC-105']);
    } else {
      assert.equal(valve.kind,'valve');
      assert.equal(sensor.tag.split('-')[1],valve.tag.split('-')[1]);
    }
  }
  const unknown=structuredClone(model);
  delete unknown.units.find(u=>u.id==='feed-heater-01').process_role;
  assert.ok(!candidate.candidateDefaults(unknown).pid.utilities.some(u=>u.unit_id==='feed-heater-01'));
  assert.ok(defaults.pid.utilities.filter(u=>u.kind==='relief').every(u=>u.basis.includes('排放去向')));
  assert.equal(defaults.pid.utilities.find(u=>u.id==='candidate-column-relief').tap.fraction,.35);
  const bindings=Object.fromEntries(items.map(item=>[item.id,item.stream_id]));
  assert.equal(bindings['feed-valve'],'feed-heated');
  assert.equal(bindings['reflux-fic'],'reflux');
  assert.equal(bindings['overhead-pic'],'overhead');
  assert.equal(bindings['drum-lic'],'distillate');
  assert.equal(items.find(item=>item.id==='drum-lic').equipment_anchor.unit_id,'reflux-drum-01');
  assert.equal(items.find(item=>item.id==='drum-lic').pfd_anchor,undefined);
  assert.equal(bindings['bottom-valve'],'bottoms');
  assert.ok(items.every(item=>item.status==='proposed' && (model.streams.some(s=>s.id===item.stream_id) ||
    defaults.pid.utilities.some(u=>`utility:${u.id}`===item.stream_id))));
  assert.ok(defaults.pid.signals.some(s=>s.source_id==='overhead-pic' && s.target_id==='cws-control'));
  assert.ok(defaults.pid.signals.some(s=>s.source_id==='bottom-tic' && s.target_id==='steam-fic'));
  assert.ok(defaults.pid.signals.some(s=>s.source_id==='steam-fic' && s.target_id==='steam-control'));
  assert.equal(bindings['steam-fic'],'utility:candidate-steam');
  assert.ok(defaults.pid.signals.some(s=>s.source_id==='bottom-lic' && s.target_id==='bottom-valve'));
  assert.equal(items.find(item=>item.id==='bottom-lic').equipment_anchor.unit_id, 'column-01');
  const ambiguous=structuredClone(model);
  ambiguous.streams.push({...structuredClone(ambiguous.streams.find(s=>s.id==='reflux')),id:'second-reflux'});
  assert.equal(candidate.candidateDefaults(ambiguous),null);
  const renamed={...model,case_id:'independent-case'};
  assert.equal(candidate.candidateDefaults(renamed).pid.pump_stations.length,3);
  model.provenance.origin='aspen-export';
  assert.equal(candidate.candidateDefaults(model),null);
});

test('典型连续候选保留 Aspen 三条物流，其他数据不捏造且端点标为假设',async()=>{
  const original=importer.mapT101(run,digest), output=candidate.buildCandidate(run,digest);
  assert.equal(output.units.length,7);assert.equal(output.streams.length,11);
  for(const id of ['FEED','DIST','BOTTOM']){
    const a=original.streams.find(s=>s.id===id),b=output.streams.find(s=>s.id===id);
    for(const field of ['temperature_k','pressure_pa_abs','mass_flow_kg_h','mass_fractions'])assert.deepEqual(b[field],a[field]);
    assert.equal(b.field_provenance.from.origin,'assumption');assert.equal(b.field_provenance.to.origin,'assumption');
  }
  for(const s of output.streams.filter(s=>s.id.startsWith('CAND-'))){
    for(const field of ['temperature_k','pressure_pa_abs','mass_flow_kg_h','mass_fractions'])assert.equal(s[field],null);
    assert.equal(s.field_provenance.from.origin,'assumption');assert.equal(s.field_provenance.to.origin,'assumption');
  }
  assert.ok(output.units.every(u=>u.field_provenance.type.origin==='assumption'));
  assert.match(output.engineering_basis.unresolved,/-12 kW/);assert.match(output.engineering_basis.unresolved,/15 kW/);
  const schema=JSON.parse(await readFile('schema/aspen-result.schema.json','utf8'));
  assert.deepEqual(validation.createValidator(schema)(output),{valid:true,errors:[]});
  const layout=candidate.candidateDefaults(output);assert.ok(layout.positions['unit:T101CONT']);
  assert.ok(!layout.annotations.some(a=>a.id==='candidate-feed-valve'));
  assert.equal(layout.pid.items.length,26);assert.equal(layout.pid.signals.length,6);
  assert.ok(layout.pid.items.every(item=>(item.pfd_anchor || item.equipment_anchor) && item.status==='proposed'));
  assert.equal(candidate.candidateDefaults(original),null);
});

test('模拟依据使用带来源的结构化值，普通说明变化不改变图面数据',async()=>{
  const input=structuredClone(run);
  input.requested_input.column_hydraulics={sections:[{stageFrom:2,stageTo:6}]};
  const out=candidate.buildCandidate(input,digest), basis=out.candidate_scheme.module_basis;
  assert.equal(basis.condenser_duty_kw.value,-12);
  assert.match(basis.condenser_duty_kw.source_reference,/aspen_outputs\/condenser_duty\/value/);
  assert.equal(basis.theoretical_stages.value,20);
  assert.deepEqual(basis.packing_sections.value,[{stage_from:2,stage_to:6}]);
  const notes=candidate.candidateDefaults(out).annotations.filter(a=>/candidate-(condenser-duty|reboiler-duty|column-basis)/.test(a.id));
  assert.equal(notes.length,3);
  const changed=structuredClone(out);changed.engineering_basis.unresolved='用户修改了待办说明';
  assert.deepEqual(candidate.candidateDefaults(changed).annotations.filter(a=>/candidate-(condenser-duty|reboiler-duty|column-basis)/.test(a.id)),notes);
  const fake=structuredClone(out);delete fake.candidate_scheme.module_basis;
  assert.equal(candidate.candidateDefaults(fake).annotations.filter(a=>/candidate-(condenser-duty|reboiler-duty|column-basis)/.test(a.id)).length,0);
  const manual=structuredClone(out);manual.provenance.origin='manual';
  assert.match(candidate.candidateDefaults(manual).annotations.find(a=>a.id==='candidate-condenser-duty').text,/^输入模块/);
  const invalid=structuredClone(input);invalid.aspen_outputs.condenser_duty.raw_unit='MW';invalid.requested_input.column_hydraulics.sections=[{stageFrom:6,stageTo:2}];
  const untrusted=candidate.buildCandidate(invalid,digest);
  assert.equal(untrusted.candidate_scheme.module_basis.condenser_duty_kw,undefined);
  assert.equal(untrusted.candidate_scheme.module_basis.packing_sections,undefined);
  const many=structuredClone(input);many.requested_input.column_hydraulics.sections=Array.from({length:100},(_,i)=>({stageFrom:i+1,stageTo:i+1}));
  const manyOut=candidate.buildCandidate(many,digest),label=candidate.candidateDefaults(manyOut).annotations.find(a=>a.id==='candidate-column-basis').text;
  assert.ok(label.length<=200);assert.match(label,/完整分段见绘图依据/);
  assert.equal(manyOut.candidate_scheme.module_basis.packing_sections.value.length,100);
  const schema=JSON.parse(await readFile('schema/aspen-result.schema.json','utf8'));
  assert.deepEqual(validation.createValidator(schema)(out),{valid:true,errors:[]});
});

test('组成比例不能唯一匹配时不猜测组分身份',()=>{
  const ambiguous=structuredClone(run);
  ambiguous.streams.FEED=value(100,25,{A:.5,B:.5});
  ambiguous.requested_input.feed_composition=[{name:'甲',cas:'1',mass_percent:50},{name:'乙',cas:'2',mass_percent:50}];
  assert.deepEqual(candidate.buildCandidate(ambiguous,digest).components.map(c=>[c.name,c.cas]),[['A',null],['B',null]]);
  assert.throws(()=>candidate.buildCandidate({...run,status:'FAILED'},digest),/仅接受/);
});

test('单模块已有端口属性时拒绝丢失信息的自动展开',()=>{
  const original=importer.mapT101(run,digest);
  original.units[0].ports[0].phase='liquid';
  const before=structuredClone(original);
  assert.match(candidate.expansionProtection(original),/端口已登记/);
  assert.throws(()=>candidate.expandSingle(original),/无法可靠继承/);
  assert.deepEqual(original,before);
});

test('自动补位号及设备类型保留原始值与字段来源',()=>{
  const original=importer.mapT101(run,digest), tower=original.units[0];
  tower.tag=null;
  tower.field_provenance.tag={origin:'manual',source_reference:'位号尚未确定'};
  tower.field_provenance.type={origin:'manual',source_reference:'已核对单模块类型'};
  const expanded=candidate.expandSingle(original).units.find(u=>u.id===tower.id);
  assert.equal(expanded.tag,'T-101');
  assert.equal(expanded.field_provenance.tag.origin,'assumption');
  assert.equal(expanded.field_provenance.tag.original_json,'null');
  assert.equal(expanded.field_provenance.tag.original_source_reference,'位号尚未确定');
  assert.equal(expanded.field_provenance.type.origin,'assumption');
  assert.equal(expanded.field_provenance.type.original_json,'"distillation-column"');
  assert.equal(expanded.field_provenance.type.original_source_reference,'已核对单模块类型');
  assert.equal(tower.tag,null);
});

test('用户明确选择其他单模块的三条物流后可生成候选并保留原始身份和来源',async()=>{
  const source=importer.mapT101(run,digest);
  source.case_id='OTHER-CASE';source.provenance.origin='manual';source.units[0].id='COL-A';
  const names={FEED:'RAW-01',DIST:'TOP-01',BOTTOM:'BOT-01'};
  for(const stream of source.streams){
    stream.id=names[stream.id];
    if(stream.from)stream.from.unit_id='COL-A';
    if(stream.to)stream.to.unit_id='COL-A';
  }
  const before=structuredClone(source),selection={feed:'RAW-01',distillate:'TOP-01',bottoms:'BOT-01'};
  assert.equal(candidate.canExpand(source),false);
  assert.equal(candidate.canExpandSelection(source,selection),true);
  const out=candidate.expandSelected(source,selection),defaults=candidate.candidateDefaults(out);
  assert.deepEqual(source,before);
  assert.equal(out.candidate_scheme.status,'assumption');
  assert.equal(out.field_provenance.candidate_scheme.origin,'assumption');
  assert.deepEqual(out.candidate_scheme.bindings,{column_id:'COL-A',feed_stream_id:'RAW-01',distillate_stream_id:'TOP-01',bottoms_stream_id:'BOT-01'});
  const editedNotes=structuredClone(out);editedNotes.provenance.notes='用户重新填写的说明';
  assert.ok(candidate.candidateDefaults(editedNotes), '已登记方案不依赖说明文字触发');
  editedNotes.candidate_scheme.bindings.feed_stream_id='BOT-01';
  assert.equal(candidate.candidateDefaults(editedNotes),null,'绑定失配时不能自动生成管线控制对象');
  delete editedNotes.candidate_scheme;editedNotes.provenance.notes='典型连续精馏候选（待确认）';
  assert.equal(candidate.candidateDefaults(editedNotes),null,'其他案例不能靠说明文字冒充历史 T101 方案');
  assert.equal(out.units.find(u=>u.id==='COL-A').process_role,'distillation-column');
  assert.ok(defaults.positions['unit:COL-A']);
  for(const [role,id] of [['feed-valve','RAW-01'],['dist-valve','TOP-01'],['bottom-valve','BOT-01']])
    assert.equal(defaults.pid.items.find(item=>item.id===role).stream_id,id);
  for(const old of source.streams){
    const current=out.streams.find(item=>item.id===old.id);
    assert.equal(current.mass_flow_kg_h,old.mass_flow_kg_h);
    assert.deepEqual(current.field_provenance.mass_flow_kg_h,old.field_provenance.mass_flow_kg_h);
  }
  assert.equal(candidate.canExpandSelection(source,{...selection,bottoms:'TOP-01'}),false);
  assert.equal(candidate.canExpandSelection(source,{...selection,feed:'TOP-01',distillate:'RAW-01'}),false);
  const withExtraPort=structuredClone(source);withExtraPort.units[0].ports.push({id:'unused',direction:'out'});
  assert.equal(candidate.canExpandSelection(withExtraPort,selection),false);
  const collided=structuredClone(source);collided.units[0].tag='v-101';collided.streams[0].tag='s-101';
  const renumbered=candidate.expandSelected(collided,selection);
  assert.equal(renumbered.units.find(u=>u.id==='COL-A').tag,'v-101');
  assert.notEqual(renumbered.units.find(u=>u.id==='CAND-FEED-TANK').tag.toUpperCase(),'V-101');
  assert.equal(new Set(renumbered.streams.map(s=>s.tag.toUpperCase())).size,renumbered.streams.length);
  assert.throws(()=>candidate.expandSelected(source,{...selection,bottoms:'TOP-01'}),/请选择唯一塔单元/);
  const schema=JSON.parse(await readFile('schema/aspen-result.schema.json','utf8'));
  assert.deepEqual(validation.createValidator(schema)(out),{valid:true,errors:[]});
});

test('内置连续工艺是可编辑候选并保留原始单块工况',async()=>{
  const model=JSON.parse(await readFile('fixtures/project/t101-continuous.json','utf8'));
  const source=JSON.parse(await readFile('fixtures/project/t101-single-module.json','utf8'));
  assert.equal(source.units.length,1);assert.equal(model.units.length,7);
  assert.deepEqual(model.components.map(c=>c.name),['乙二醇','己二醇','甘油']);
  for(const old of source.streams){const current=model.streams.find(s=>s.id===old.id);
    for(const key of ['temperature_k','pressure_pa_abs','mass_flow_kg_h','mass_fractions'])assert.deepEqual(current[key],old[key]);}
  assert.match(model.provenance.notes,/候选/);assert.ok(candidate.candidateDefaults(model));
  const legacy=structuredClone(model);delete legacy.candidate_scheme;
  assert.ok(candidate.candidateDefaults(legacy),'历史 T101 候选可按原规则读取');
});

test('独立项目按角色及接管推导泵组与保护动作，保留其位号和物流身份',async()=>{
  const model=JSON.parse(await readFile('fixtures/project/t101-continuous.json','utf8'));
  const ids=new Map(model.units.map((u,i)=>[u.id,'UNIT-'+i]));
  const streams=new Map(model.streams.map((s,i)=>[s.id,'FLOW-'+i]));
  for (const u of model.units) {
    u.id=ids.get(u.id);
    for (const p of u.ports) p.id='nozzle-'+p.id;
  }
  for (const s of model.streams) {
    s.id=streams.get(s.id);
    for (const e of [s.from,s.to].filter(Boolean)) {
      e.unit_id=ids.get(e.unit_id);
      e.port_id='nozzle-'+e.port_id;
    }
  }
  const binding=model.candidate_scheme.bindings;
  binding.column_id=ids.get(binding.column_id);
  for (const key of ['feed_stream_id','distillate_stream_id','bottoms_stream_id']) binding[key]=streams.get(binding[key]);
  const pid=candidate.candidateDefaults(model).pid;
  assert.deepEqual(pid.pump_stations.map(s=>[s.unit_id,s.inlet,s.outlet,s.standby]),[
    [ids.get('CAND-FEED-PUMP'),streams.get('CAND-FEED-SUCTION'),streams.get('FEED'),false],
    [ids.get('CAND-REFLUX-PUMP'),streams.get('CAND-REFLUX-SUCTION'),streams.get('CAND-REFLUX'),false]
  ]);
  const low=pid.interlocks.find(r=>r.id==='drum-level-ll');
  assert.equal(low.source_id,ids.get('CAND-REFLUX-DRUM'));
  assert.equal(pid.items.find(i=>i.id===low.sensor_id).equipment_anchor.unit_id,low.source_id);
  assert.deepEqual(low.effects,[{kind:'pump',id:ids.get('CAND-REFLUX-PUMP'),action:'stop'}]);
  const edited={...pid,pump_stations:[],interlocks:[]};
  assert.equal(candidate.completeProjectDetails(model,edited),edited);
  assert.equal(candidate.completeProjectDetails(model,pid),pid);
  const ambiguous=structuredClone(model);
  const discharge=ambiguous.streams.find(s=>s.id===binding.feed_stream_id);
  ambiguous.streams.push({...discharge,id:'second-discharge'});
  assert.equal(candidate.candidateDefaults(ambiguous),null);
  const pump=model.units.find(u=>u.process_role==='reflux-pump');
  pump.ports.find(p=>p.process_role==='pump-suction').direction='out';
  assert.equal(candidate.candidateDefaults(model),null);
});

test('公用工程热源绑定不唯一时保留泵详图，不生成无依据的联锁动作',async()=>{
  const model=JSON.parse(await readFile('fixtures/project/t101-continuous.json','utf8'));
  const pid=candidate.candidateDefaults(model).pid;
  const older={...pid,items:pid.items.filter(i=>!i.id.startsWith('trip-')&&!i.id.endsWith('-shutdown'))};
  delete older.interlocks;
  const steam=older.utilities.find(u=>u.fluid_code==='STM');
  older.utilities=[...older.utilities,{...steam,id:'second-heat-source'}];
  const result=candidate.completeProjectDetails(model,older);
  assert.equal(result.interlocks,undefined);
  assert.deepEqual(result.pump_stations,pid.pump_stations);
  assert.equal(result.items.length,older.items.length);
});

test('展开已有单模块保留用户修改、名称、编号和字段来源，原始数据不变',async()=>{
  const model=JSON.parse(await readFile('fixtures/project/t101-single-module.json','utf8'));
  const feed=model.streams.find(s=>s.id==='FEED');feed.name='人工确认的进料';feed.tag='103';feed.mass_flow_kg_h=612;
  feed.field_provenance.mass_flow_kg_h={origin:'manual',source_reference:'工程师修正'};
  feed.field_provenance.mass_fractions={origin:'manual',source_reference:'人工组成'};
  feed.boundary={side:'from',material:'原料',location:'原料区'};
  model.units[0].tag='T-旧';model.engineering_basis={utilities:'旧版依据保留'};
  model.units[0].process_role='existing-reviewed-role';
  model.units[0].field_provenance.process_role={origin:'manual',source_reference:'用户已登记用途'};
  const original=structuredClone(model);assert.equal(candidate.canExpand(model),true);
  const out=candidate.expandSingle(model),expanded=out.streams.find(s=>s.id==='FEED');
  assert.deepEqual(model,original);assert.equal(expanded.name,'人工确认的进料');assert.equal(expanded.tag,'103');assert.equal(expanded.mass_flow_kg_h,612);
  assert.deepEqual(expanded.field_provenance.mass_flow_kg_h,feed.field_provenance.mass_flow_kg_h);
  assert.deepEqual(expanded.field_provenance.mass_fractions,feed.field_provenance.mass_fractions);
  assert.equal(expanded.field_provenance.to.original_json,JSON.stringify(feed.to));
  assert.equal(expanded.field_provenance.to.origin,'assumption');assert.equal(expanded.boundary,undefined);
  assert.deepEqual(out.streams.find(s=>s.id==='CAND-RAW').boundary,feed.boundary);
  assert.equal(out.units.find(u=>u.id==='T101CONT').tag,'T-旧');assert.equal(out.engineering_basis.utilities,'旧版依据保留');
  assert.equal(out.units.find(u=>u.id==='T101CONT').process_role,'existing-reviewed-role');
  assert.equal(out.units.find(u=>u.id==='T101CONT').field_provenance.process_role.source_reference,'用户已登记用途');
  const schema=JSON.parse(await readFile('schema/aspen-result.schema.json','utf8'));
  assert.deepEqual(validation.createValidator(schema)(out),{valid:true,errors:[]});
  assert.equal(candidate.canExpand(out),false);assert.throws(()=>candidate.expandSingle(out),/仅能/);
});

test('Aspen 理论级数不冒充实际塔板数，保留依据与人工登记',async()=>{
  const schema=JSON.parse(await readFile('schema/aspen-result.schema.json','utf8'));
  const output=candidate.buildCandidate(run,digest);
  const tower=output.units.find(u=>u.id==='T101CONT');
  assert.equal(tower.engineering_specs?.tray_count,undefined);
  assert.match(output.engineering_basis.unresolved,/理论级 20/);
  const condenser=output.units.find(u=>u.id==='CAND-CONDENSER');
  assert.equal(condenser.process_role,'overhead-condenser');
  assert.equal(condenser.field_provenance.process_role.origin,'assumption');
  assert.deepEqual(condenser.ports.map(p=>[p.service,p.phase,p.field_provenance.phase.origin]),[['process','vapor','assumption'],['process','liquid','assumption']]);
  assert.deepEqual(condenser.ports.map(p=>p.side),['top','bottom']);
  assert.deepEqual(validation.createValidator(schema)(output),{valid:true,errors:[]});
  for(const stages of [undefined,null,0,1001,20.5,'20']){
    const noStages={...run,requested_input:{...run.requested_input,theoretical_stages:stages}};
    const out=candidate.buildCandidate(noStages,digest);
    assert.equal(out.units.find(u=>u.id==='T101CONT').engineering_specs,undefined,`stages=${stages}`);
  }
  const manual=importer.mapT101(run,digest);
  manual.units[0].engineering_specs={tray_count:{value:24,source_reference:'塔内件图（人工登记）'}};
  const kept=candidate.expandSingle(manual,run).units.find(u=>u.id==='T101CONT');
  assert.equal(kept.engineering_specs.tray_count.value,24);
  assert.equal(kept.engineering_specs.tray_count.source_reference,'塔内件图（人工登记）');
});
