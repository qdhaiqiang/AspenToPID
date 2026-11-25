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
  assert.equal(layout.pid.items.length,8);assert.equal(layout.pid.signals.length,2);
  assert.ok(layout.pid.items.every(item=>item.pfd_anchor && item.status==='proposed'));
  assert.equal(candidate.candidateDefaults(original),null);
});

test('组成比例不能唯一匹配时不猜测组分身份',()=>{
  const ambiguous=structuredClone(run);
  ambiguous.streams.FEED=value(100,25,{A:.5,B:.5});
  ambiguous.requested_input.feed_composition=[{name:'甲',cas:'1',mass_percent:50},{name:'乙',cas:'2',mass_percent:50}];
  assert.deepEqual(candidate.buildCandidate(ambiguous,digest).components.map(c=>[c.name,c.cas]),[['A',null],['B',null]]);
  assert.throws(()=>candidate.buildCandidate({...run,status:'FAILED'},digest),/仅接受/);
});

test('内置连续工艺是可编辑候选并保留原始单块工况',async()=>{
  const model=JSON.parse(await readFile('fixtures/project/t101-continuous.json','utf8'));
  const source=JSON.parse(await readFile('fixtures/project/t101-single-module.json','utf8'));
  assert.equal(source.units.length,1);assert.equal(model.units.length,7);
  assert.deepEqual(model.components.map(c=>c.name),['乙二醇','己二醇','甘油']);
  for(const old of source.streams){const current=model.streams.find(s=>s.id===old.id);
    for(const key of ['temperature_k','pressure_pa_abs','mass_flow_kg_h','mass_fractions'])assert.deepEqual(current[key],old[key]);}
  assert.match(model.provenance.notes,/候选/);assert.ok(candidate.candidateDefaults(model));
});

test('展开已有单模块保留用户修改、名称、编号和字段来源，原始数据不变',async()=>{
  const model=JSON.parse(await readFile('fixtures/project/t101-single-module.json','utf8'));
  const feed=model.streams.find(s=>s.id==='FEED');feed.name='人工确认的进料';feed.tag='103';feed.mass_flow_kg_h=612;
  feed.field_provenance.mass_flow_kg_h={origin:'manual',source_reference:'工程师修正'};
  feed.field_provenance.mass_fractions={origin:'manual',source_reference:'人工组成'};
  feed.boundary={side:'from',material:'原料',location:'原料区'};
  model.units[0].tag='T-旧';model.engineering_basis={utilities:'旧版依据保留'};
  const original=structuredClone(model);assert.equal(candidate.canExpand(model),true);
  const out=candidate.expandSingle(model),expanded=out.streams.find(s=>s.id==='FEED');
  assert.deepEqual(model,original);assert.equal(expanded.name,'人工确认的进料');assert.equal(expanded.tag,'103');assert.equal(expanded.mass_flow_kg_h,612);
  assert.deepEqual(expanded.field_provenance.mass_flow_kg_h,feed.field_provenance.mass_flow_kg_h);
  assert.deepEqual(expanded.field_provenance.mass_fractions,feed.field_provenance.mass_fractions);
  assert.equal(expanded.field_provenance.to.original_json,JSON.stringify(feed.to));
  assert.equal(expanded.field_provenance.to.origin,'assumption');assert.equal(expanded.boundary,undefined);
  assert.deepEqual(out.streams.find(s=>s.id==='CAND-RAW').boundary,feed.boundary);
  assert.equal(out.units.find(u=>u.id==='T101CONT').tag,'T-旧');assert.equal(out.engineering_basis.utilities,'旧版依据保留');
  const schema=JSON.parse(await readFile('schema/aspen-result.schema.json','utf8'));
  assert.deepEqual(validation.createValidator(schema)(out),{valid:true,errors:[]});
  assert.equal(candidate.canExpand(out),false);assert.throws(()=>candidate.expandSingle(out),/仅能/);
});
