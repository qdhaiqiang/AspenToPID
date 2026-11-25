// Compare a limited structural schema against the running candidate checker.
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import Ajv2020 from 'ajv/dist/2020.js';
const origin=process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190',url=new URL(origin);
if(!['127.0.0.1','localhost','::1'].includes(url.hostname))throw Error('只允许本机隔离测试服务');
const schema=JSON.parse(await readFile('schema/aspen-branch-preview.schema.json','utf8'));
const valid=new Ajv2020({allErrors:true,strict:false}).compile(schema),base=JSON.parse(await readFile('fixtures/synthetic/fine-methanol-water.json','utf8'));
base.schema_version='0.3.0';base.junctions=[{id:'j1',name:'合成分支',ports:[{id:'in',direction:'in'},{id:'a',direction:'out'},{id:'b',direction:'out'}],source:{origin:'manual',source_reference:'合成测试'}}];
base.streams[0].to={junction_id:'j1',port_id:'in'};const branch=structuredClone(base.streams[0]);branch.id='branch-a';branch.name='分支 A';branch.from={junction_id:'j1',port_id:'a'};branch.to={unit_id:'column-01',port_id:'feed'};base.streams.push(branch);
async function check(candidate){const r=await fetch(origin+'/api/pfd/branch-candidate-check',{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify({case:candidate})});assert.equal(r.status,200,await r.clone().text());return r.json()}
assert.equal(valid(base),true,JSON.stringify(valid.errors));assert.equal((await check(base)).candidate_contract_ok,true);
const missing=structuredClone(base);missing.streams[0].to.junction_id='missing';assert.equal(valid(missing),true);assert.equal((await check(missing)).candidate_contract_ok,false);
const badFraction=structuredClone(base);badFraction.streams[0].mass_fractions={methanol:0.1,water:0.1};assert.equal(valid(badFraction),true);assert.equal((await check(badFraction)).candidate_contract_ok,false);
const wrongDirection=structuredClone(base);wrongDirection.streams[0].to.port_id='a';assert.equal(valid(wrongDirection),true);assert.equal((await check(wrongDirection)).candidate_contract_ok,false);
const mixed=structuredClone(base);mixed.streams[0].to.unit_id='column-01';assert.equal(valid(mixed),false);assert.equal((await check(mixed)).candidate_contract_ok,false);
console.log('PASS: preview structural schema and server checker; topology and balance require the server');
