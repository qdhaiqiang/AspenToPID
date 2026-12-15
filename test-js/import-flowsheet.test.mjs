import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import { createRequire } from 'node:module';
const require=createRequire(import.meta.url);
const {mapFlowsheet}=require('../src/cljs/aspen_to_pid/frontend/aspen-flowsheet-import.js');
const {createValidator,checkSyntheticBalance,checkSyntheticBalanceDetails}=require('../src/cljs/aspen_to_pid/frontend/validation.js');
const source=JSON.parse(fs.readFileSync(new URL('../fixtures/import/synthetic-flowsheet.json',import.meta.url)));
const schema=JSON.parse(fs.readFileSync(new URL('../schema/aspen-result.schema.json',import.meta.url)));
const convert=x=>mapFlowsheet(x,'a'.repeat(64));
const copy=()=>structuredClone(source);
test('设备和端口工艺语义按输入保留并记录来源，未知相态不会被猜测',()=>{
  const input=copy();
  input.blocks[0].process_role='distillation-column';
  Object.assign(input.blocks[0].ports[0],{service:'process',phase:'liquid',process_role:'feed'});
  const out=convert(input), unit=out.units[0], port=unit.ports[0];
  assert.equal(unit.process_role,'distillation-column');
  assert.deepEqual([port.service,port.phase,port.process_role],['process','liquid','feed']);
  assert.match(unit.field_provenance.process_role.source_reference,/\/blocks\/0\/process_role$/);
  assert.match(port.field_provenance.phase.source_reference,/\/blocks\/0\/ports\/0\/phase$/);
  assert.equal(createValidator(schema)(out).valid,true);
  const missing=copy(); assert.equal(convert(missing).units[0].ports[0].phase,undefined);
  for(const bad of ['gas','steam','']) { const data=copy(); data.blocks[0].ports[0].phase=bad; assert.throws(()=>convert(data),/相态/); }
});
test('multi-block topology and documented quantities survive import',()=>{
  const input=copy(); input.streams[0].temperature={value:25,unit:'C'}; input.streams[0].pressure={value:1,unit:'bar(abs)'}; input.streams[0].mass_flow={value:100/3600,unit:'kg/s'};
  const out=convert(input); assert.equal(out.units.length,3); assert.equal(out.streams[0].temperature_k,298.15); assert.equal(out.streams[0].pressure_pa_abs,100000); assert.ok(Math.abs(out.streams[0].mass_flow_kg_h-100)<1e-10);
  assert.equal(out.streams[0].from,null); assert.deepEqual(out.streams[0].to,{unit_id:'column-01',port_id:'feed'});
  assert.equal(out.provenance.origin,'synthetic'); assert.equal(out.provenance.review_status,'unreviewed');
  assert.equal(out.streams[0].field_provenance.mass_fractions.origin,'imported');
  assert.match(out.components[0].field_provenance.name.source_reference,/components/);
  assert.equal(out.simulation.field_provenance.property_method.origin,'unknown');
  assert.equal(createValidator(schema)(out).valid,true); assert.deepEqual(checkSyntheticBalance(out),[]);
});
test('unknown endpoints, flow, fractions, and gauge pressure never become inferred values',()=>{
  for(const mutate of [x=>delete x.streams[0].from,x=>x.streams[0].from={kind:'unknown'},x=>x.streams[0].pressure={value:1,unit:'barg'}]) {
    const input=copy(); mutate(input); assert.throws(()=>convert(input));
  }
});
test('来源引用的数组下标指向输入文件中的设备、端口、组分及物流字段',()=>{
  const input=copy();
  input.components.reverse(); input.blocks.reverse(); input.streams.reverse();
  input.blocks[0].ports[0].side='left';
  input.streams[0].temperature={value:25,unit:'C'};
  const out=convert(input);
  assert.match(out.components[0].field_provenance.name.source_reference,/\/components\/0\/name$/);
  assert.equal(out.components[0].name,input.components[0].name);
  assert.match(out.units[0].field_provenance.name.source_reference,/\/blocks\/0\/name;/);
  assert.match(out.units[0].ports[0].field_provenance.side.source_reference,/\/blocks\/0\/ports\/0\/side$/);
  assert.match(out.streams[0].field_provenance.temperature_k.source_reference,/\/streams\/0\/temperature$/);
  assert.deepEqual(JSON.parse(out.streams[0].field_provenance.temperature_k.original_json),input.streams[0].temperature);
});
test('缺失流量及组成保留待定，不视作零或平衡通过',()=>{
  const input=copy(); delete input.streams[0].mass_flow; delete input.streams[0].mass_fractions;
  input.blocks[0].ports[0].side='left'; input.blocks[0].ports[0].offset=0.4; input.blocks[0].tag='T-100'; input.streams[0].tag='S-100';
  const out=convert(input); assert.equal(out.streams[0].mass_flow_kg_h,null); assert.equal(out.streams[0].mass_fractions,null);
  assert.equal(out.streams[0].field_provenance.mass_fractions.origin,'unknown');
  assert.equal(out.units[0].ports[0].offset,0.4); assert.equal(out.units[0].tag,'T-100'); assert.equal(out.streams[0].tag,'S-100');
  assert.equal(createValidator(schema)(out).valid,true);
  assert.ok(checkSyntheticBalanceDetails(out).skipped.some(x=>x.includes('未进行')));
  const missing=copy(); delete missing.components; missing.streams.forEach(s=>delete s.mass_fractions);
  assert.equal(createValidator(schema)(convert(missing)).valid,true);
});
test('新导入缺少部分组分时指出路径；旧数据的平衡检查不得把缺项当零',()=>{
  const input=copy();
  const missingId=input.components[1].id;
  input.streams[0].mass_fractions={[input.components[0].id]:1};
  assert.throws(()=>convert(input),error=>error.message.includes('/streams/0/mass_fractions') && error.message.includes(missingId));
  const complete=copy(); complete.streams[0].mass_fractions={[complete.components[0].id]:1,[missingId]:0};
  assert.equal(convert(complete).streams[0].mass_fractions[missingId],0);
  const legacy=convert(copy()); legacy.streams[0].mass_fractions={[legacy.components[0].id]:1};
  const result=checkSyntheticBalanceDetails(legacy);
  assert.ok(result.skipped.some(x=>x.includes(legacy.units[0].id)));
  assert.ok(result.errors.some(x=>x.includes(legacy.components[0].id)));
});
test('rejects duplicated ports, wrong direction, unknown components and invalid digest',()=>{
  let input=copy(); input.streams[1].to=input.streams[0].to; assert.throws(()=>convert(input),/占用/);
  input=copy(); input.streams[0].to={kind:'port',unit_id:'column-01',port_id:'top'}; assert.throws(()=>convert(input),/方向/);
  input=copy(); input.streams[0].mass_fractions={mystery:1}; assert.throws(()=>convert(input),/质量分数/);
  assert.throws(()=>mapFlowsheet(copy(),'invalid'),/SHA-256/);
});
test('合成案例不得静默覆盖相互矛盾的输入运行状态',()=>{
  const bad=copy(); bad.simulation.run_status='converged';
  assert.throws(()=>convert(bad),/运行状态与来源冲突/);
  const unspecified=copy(); delete unspecified.simulation.run_status;
  const inferred=convert(unspecified);
  assert.equal(inferred.simulation.run_status,'synthetic');
  assert.equal(inferred.simulation.field_provenance.run_status.origin,'synthetic');
  assert.match(inferred.simulation.field_provenance.run_status.source_reference,/\/origin$/);
  assert.equal(convert(copy()).simulation.field_provenance.run_status.origin,'imported');
});
test('不支持的字段明确拒绝并定位，避免丢失源文件信息',()=>{
  for (const [mutate,path] of [
    [v=>{v.extra='x';},'/'],
    [v=>{v.simulation.notes='x';},'/simulation'],
    [v=>{v.blocks[0].ports[0].diameter=100;},'/blocks/0/ports/0'],
    [v=>{v.streams[0].pressure={value:1,unit:'bar(abs)',reference:'unknown'};},'/streams/0/pressure'],
    [v=>{v.streams[0].density=10;},'/streams/0'],
  ]) {
    const input=copy(); mutate(input);
    assert.throws(()=>convert(input),error=>error.message.includes(path) && error.message.includes('不支持的字段'));
  }
  const tooLong=copy(); tooLong.blocks[0].model_class='x'.repeat(151);
  assert.throws(()=>convert(tooLong),/model_class/);
});
test('unknown equipment mapping stays generic rather than inferred from model class',()=>{
  const input=copy(); delete input.blocks[0].pfd_type; input.blocks[0].model_class='RADFRAC'; const unit=convert(input).units[0];
  assert.equal(unit.type,'other'); assert.equal(unit.field_provenance.type.origin,'unknown');
});

test('显式自定义类型保留编码，且不推断设备形状或连接',()=>{
  const input=copy(); input.blocks[0].pfd_type='filter';
  const converted=convert(input);
  assert.equal(converted.units[0].type,'filter');
  assert.equal(converted.units[0].field_provenance.type.origin,'imported');
  assert.deepEqual(converted.streams[0].to,{unit_id:input.streams[0].to.unit_id,port_id:input.streams[0].to.port_id});
  input.blocks[0].pfd_type='not a valid id'; assert.throws(()=>convert(input),/设备类型 ID/);
});
