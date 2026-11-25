import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {spawnSync} from 'node:child_process';
import Ajv2020 from 'ajv/dist/2020.js';
const load=path=>JSON.parse(readFileSync(path,'utf8'));
const legacySchema=load('schema/aspen-result.schema.json'),schema=load('schema/aspen-branch-preview.schema.json');
const validate=new Ajv2020({allErrors:true,strict:false}).compile(schema),legacy=new Ajv2020({allErrors:true,strict:false}).compile(legacySchema);
const candidate=()=>{
 const data=load('fixtures/synthetic/fine-methanol-water.json');data.schema_version='0.3.0';
 data.junctions=[{id:'j1',name:'合成分支',ports:[{id:'in',direction:'in'},{id:'a',direction:'out'},{id:'b',direction:'out'}],source:{origin:'manual',source_reference:'合成测试'}}];
 data.streams[0].to={junction_id:'j1',port_id:'in'};
 const stream=structuredClone(data.streams[0]);stream.id='branch-a';stream.name='分支 A';stream.from={junction_id:'j1',port_id:'a'};stream.to={unit_id:'column-01',port_id:'feed'};
 data.streams.push(stream);return data;
};
test('支路预览结构契约可重现，旧契约继续拒绝候选',()=>{
 const check=spawnSync(process.execPath,['scripts/generate-branch-preview-schema.mjs','--check'],{encoding:'utf8'});assert.equal(check.status,0,check.stderr);
 const data=candidate();assert.equal(validate(data),true,JSON.stringify(validate.errors));assert.equal(legacy(data),false);
 const old=load('fixtures/synthetic/fine-methanol-water.json');assert.equal(legacy(old),true);assert.equal(validate(old),false);
});
test('结构契约拒绝混合端点、未知字段、缺失来源及不受支持的输入',()=>{
 const variants=[];
 let x=candidate();x.streams[0].to.unit_id='column-01';variants.push(x);
 x=candidate();x.junctions[0].ports[0].direction='unknown';variants.push(x);
 x=candidate();x.junctions[0].ports[0].extra=true;variants.push(x);
 x=candidate();x.junctions[0].source.source_reference=null;variants.push(x);
 x=candidate();x.junctions[0].source.origin='unknown';x.junctions[0].source.source_reference=' ';variants.push(x);
 x=candidate();x.junctions[0].unknown=true;variants.push(x);
 x=candidate();delete x.junctions;variants.push(x);
 x=candidate();x.schema_version='9.0.0';variants.push(x);
 for(const value of variants)assert.equal(validate(value),false,JSON.stringify(value));
 x=candidate();x.junctions[0].source={origin:'unknown',source_reference:null};assert.equal(validate(x),true,JSON.stringify(validate.errors));
});
test('组分原值预览上限独立，其余来源字段仍受旧上限约束',()=>{
 const data=candidate();data.streams[0].field_provenance={mass_fractions:{origin:'manual',original_json:'a'.repeat(32767)}};
 assert.equal(validate(data),true,JSON.stringify(validate.errors));
 data.streams[0].field_provenance.mass_fractions.original_json+='a';assert.equal(validate(data),false);
 data.streams[0].field_provenance={temperature_k:{origin:'manual',original_json:'a'.repeat(2001)}};assert.equal(validate(data),false);
});
test('结构契约不能单独证明拓扑和守恒',()=>{
 const data=candidate();data.streams[0].to.junction_id='missing';assert.equal(validate(data),true);
 data.streams[0].mass_fractions={methanol:0.1,water:0.1};assert.equal(validate(data),true);
});
