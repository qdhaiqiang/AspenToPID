import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import overlayImport from '../src/cljs/aspen_to_pid/frontend/t101-overlay.js';
import validation from '../src/cljs/aspen_to_pid/frontend/validation.js';
const root='artifacts/aspen-import/run-20261015-175847-216-21/';
const read=async name=>JSON.parse(await readFile(root+name,'utf8'));

test('连续流程候选支持原有三条物流映射且不改候选拓扑',async()=>{
 const model=JSON.parse(await readFile('fixtures/project/t101-continuous.json','utf8')),overlay=await read('t101-run-overlay-source.json');
 const digest=createHash('sha256').update(await readFile(root+'t101-run-overlay-source.json')).digest('hex');
 const out=overlayImport.applyOverlay(model,overlayImport.prepareOverlay(overlay,model,digest,'己二醇'));
 assert.deepEqual(out.units,model.units);
 for(const before of model.streams){const after=out.streams.find(s=>s.id===before.id);assert.deepEqual(after.from,before.from);assert.deepEqual(after.to,before.to);}
 assert.deepEqual(['FEED','DIST','BOTTOM'].map(id=>out.streams.find(s=>s.id===id).tag),['103','109','111']);
 const collision=structuredClone(model);collision.streams.find(s=>s.id==='CAND-RAW').tag='103';
 assert.throws(()=>overlayImport.prepareOverlay(overlay,collision,digest,'己二醇'),/重复/);
});

test('明确映射只更新编号与用户指定名称，保留原工况、端点和最初来源',async()=>{
 const model=await read('aspen-contract.json'),overlay=await read('t101-run-overlay-source.json');
 const digest=createHash('sha256').update(await readFile(root+'t101-run-overlay-source.json')).digest('hex');
 const before=structuredClone(model),plan=overlayImport.prepareOverlay(overlay,model,digest,'己二醇'),out=overlayImport.applyOverlay(model,plan);
 assert.deepEqual(model,before);assert.deepEqual(out.streams.map(s=>[s.id,s.tag,s.name]),[['FEED','103','含己二醇进料'],['DIST','109','含己二醇馏出液'],['BOTTOM','111','含己二醇塔底液']]);
 for(const stream of out.streams){const prior=before.streams.find(s=>s.id===stream.id);
  for(const key of ['from','to','temperature_k','pressure_pa_abs','mass_flow_kg_h','mass_fractions'])assert.deepEqual(stream[key],prior[key]);
  assert.match(stream.field_provenance.tag.source_reference,new RegExp(digest));
  assert.equal(stream.field_provenance.name.original_json,JSON.stringify(prior.name));
 }
 const schema=JSON.parse(await readFile('schema/aspen-result.schema.json','utf8'));
 assert.equal(validation.createValidator(schema)(out).valid,true);
 assert.throws(()=>overlayImport.prepareOverlay(overlay,out,digest,'己二醇'),/没有需要应用/);
});

test('映射与数据不一致、重复物流或过期预览均拒绝，空物料名称保持原名',async()=>{
 const model=await read('aspen-contract.json'),overlay=await read('t101-run-overlay-source.json'),digest='a'.repeat(64);
 const plan=overlayImport.prepareOverlay(overlay,model,digest,'');
 assert.deepEqual(overlayImport.applyOverlay(model,plan).streams.map(s=>s.name),model.streams.map(s=>s.name));
 const mismatched=structuredClone(overlay);mismatched.stream_mapping['103'].values.mass_flow_kg_h++;
 assert.throws(()=>overlayImport.prepareOverlay(mismatched,model,digest,''),/不一致/);
 const duplicated=structuredClone(overlay);duplicated.stream_mapping['109'].aspen_stream='FEED';
 assert.throws(()=>overlayImport.prepareOverlay(duplicated,model,digest,''),/唯一/);
 const changed=structuredClone(model);changed.streams[0].name='新名称';
 assert.throws(()=>overlayImport.applyOverlay(changed,plan),/变化/);
 const tampered=structuredClone(plan);tampered.operations[0].after_tag='999';
 assert.throws(()=>overlayImport.applyOverlay(model,tampered),/变化/);
 assert.throws(()=>overlayImport.prepareOverlay(overlay,model,digest,'x\ny'),/单行/);
});
