import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import csv from '../src/cljs/aspen_to_pid/frontend/stream-csv-import.js';
import validation from '../src/cljs/aspen_to_pid/frontend/validation.js';
const original=JSON.parse(fs.readFileSync('fixtures/synthetic/continuous-methanol-water-demo.json','utf8'));
const digest='a'.repeat(64);
test('CSV 预览明确单位换算并保留来源、拓扑及首次原值',()=>{
  const model=structuredClone(original), text='\ufeffstream_id,temperature_C,pressure_kPa_abs,mass_flow_kg_h\r\n"feed",25,101.325,100\r\n';
  const plan=csv.prepareCsv(text,model,digest); assert.equal(plan.operations[0].fields.temperature_k.after,298.15);
  const out=csv.applyCsv(model,plan);assert.equal(out.streams[0].pressure_pa_abs,101325); assert.deepEqual(out.streams[0].to,model.streams[0].to);
  assert.match(out.streams[0].field_provenance.temperature_k.source_reference,/sha256:/);assert.equal(model.streams[0].temperature_k,null);
  assert.equal(validation.createValidator(JSON.parse(fs.readFileSync('schema/aspen-result.schema.json','utf8')))(out).valid,true);
});
test('未知、重复、歧义单位、部分组成及过期计划均拒绝',()=>{
  for(const text of ['stream_id,temperature_C\nunknown,25','stream_id,temperature_C\nfeed,25\nfeed,26','stream_id,temperature_C,temperature_K\nfeed,25,298',
    'stream_id,mass_fraction:methanol\nfeed,1','stream_id,pressure_bar_abs\nfeed,-1','stream_id,temperature_C\n"feed,25'])
    assert.throws(()=>csv.prepareCsv(text,original,digest));
  const plan=csv.prepareCsv('stream_id,temperature_C\nfeed,25',original,digest), changed=structuredClone(original);changed.streams[0].temperature_k=300;
  assert.throws(()=>csv.applyCsv(changed,plan),/已变化/);
});
test('显式待定不同于空白，完整组分不被静默补齐',()=>{
  let input='stream_id,mass_flow_kg_h,mass_fraction:methanol,mass_fraction:water\nfeed,待定,0.5,0.5';
  let out=csv.applyCsv(original,csv.prepareCsv(input,original,digest));assert.equal(out.streams[0].mass_flow_kg_h,null);
  assert.deepEqual(out.streams[0].mass_fractions,{methanol:0.5,water:0.5});
  assert.equal(out.streams[0].field_provenance.mass_flow_kg_h.origin,'unknown');
  assert.throws(()=>csv.prepareCsv('stream_id,mass_fraction:methanol,mass_fraction:water\nfeed,1,',original,digest),/全部/);
});

test('CSV 覆盖人工工况时仍保留最早记录的值', () => {
  const copy=structuredClone(original);
  copy.streams[0].field_provenance={temperature_k:{origin:'manual',original_value:270,original_origin:'aspen-export',source_reference:'manual correction'}};
  const id=copy.streams[0].id;
  const plan=csv.prepareCsv(`stream_id,temperature_K\n${id},315\n`,copy,'a'.repeat(64));
  const applied=csv.applyCsv(copy,plan);
  assert.equal(applied.streams[0].field_provenance.temperature_k.original_json,'270');
  assert.equal(applied.streams[0].field_provenance.temperature_k.original_origin,'aspen-export');
});

test('原始来源未知时，不将后续导入来源冒充最初来源', () => {
  const copy=structuredClone(original);
  copy.streams[0].field_provenance={temperature_k:{origin:'manual',original_value:null,original_origin:'unknown',source_reference:'后续人工修改'}};
  const plan=csv.prepareCsv('stream_id,temperature_K\nfeed,315\n',copy,digest);
  const provenance=csv.applyCsv(copy,plan).streams[0].field_provenance.temperature_k;
  assert.equal(provenance.original_json,'null');
  assert.equal(provenance.original_origin,'unknown');
  assert.equal(provenance.original_source_reference,undefined);
});

test('CSV 拒绝非零下溢及不安全整数，允许真实零与可表示的极小值',()=>{
  for(const raw of ['1e-999','-1e-999','9e-3240','9007199254740993'])
    assert.throws(()=>csv.prepareCsv(`stream_id,mass_flow_kg_h\nfeed,${raw}`,original,digest),/下溢|安全整数/);
  assert.throws(()=>csv.prepareCsv('stream_id,temperature_C\nfeed,1e-999',original,digest),/下溢/);
  assert.throws(()=>csv.prepareCsv('stream_id,mass_fraction:methanol,mass_fraction:water\nfeed,1e-999,1',original,digest),/下溢/);
  for(const raw of ['0','-0','0e-999','5e-324']){
    const plan=csv.prepareCsv(`stream_id,mass_flow_kg_h\nfeed,${raw}`,original,digest);
    assert.equal(plan.operations[0].fields.mass_flow_kg_h.after,Number(raw));
  }
  const composition=csv.prepareCsv('stream_id,mass_fraction:methanol,mass_fraction:water\nfeed,0,1',original,digest);
  assert.deepEqual(composition.operations[0].fields.mass_fractions.after,{methanol:0,water:1});
});

test('CSV 文件读取同时检查实际字节数',async()=>{
  const fake={size:1,arrayBuffer:async()=>new ArrayBuffer(2*1024*1024+1)};
  await assert.rejects(csv.readCsv(fake,original),/不能超过 2 MB/);
});
