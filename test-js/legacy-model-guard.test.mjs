import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {createRequire} from 'node:module';
const require=createRequire(import.meta.url),base=JSON.parse(readFileSync('fixtures/synthetic/fine-methanol-water.json','utf8'));
const editor=require('../src/cljs/aspen_to_pid/frontend/model-editor.js'),csv=require('../src/cljs/aspen_to_pid/frontend/stream-csv-import.js'),reimport=require('../src/cljs/aspen_to_pid/frontend/result-reimport.js');
const hash='a'.repeat(64),text='stream_id,temperature_K\nfeed,315\n';
test('旧版编辑和导入路径拒绝支路或未知版本，不静默降级',()=>{
  const incoming=structuredClone(base);incoming.streams[0].temperature_k=315;
  const plan=reimport.prepare(base,incoming,hash),selected=[plan.operations[0].key],csvPlan=csv.prepareCsv(text,base,hash);
  for(const model of [{...structuredClone(base),schema_version:'0.3.0'},{...structuredClone(base),schema_version:'0.3.0',junctions:[]},{...structuredClone(base),schema_version:'0.2.0',junctions:[]},{...structuredClone(base),streams:base.streams.map((s,i)=>i===0?{...s,to:{junction_id:'j',port_id:'p'}}:s)},{...structuredClone(base),schema_version:'9.0.0'}]){
    const original=structuredClone(model);
    for(const fn of [()=>editor.applyEdit(model,null,{},{}),()=>csv.prepareCsv(text,model,hash),()=>csv.applyCsv(model,csvPlan),()=>reimport.prepare(model,incoming,hash),()=>reimport.prepare(base,model,hash),()=>reimport.apply(model,plan,selected)])
      assert.throws(fn,/不支持此工艺模型版本或连接点/);
    assert.deepEqual(model,original);
  }
  assert.equal(csv.applyCsv(base,csvPlan).schema_version,'0.2.0');
  assert.equal(reimport.apply(base,plan,selected).schema_version,'0.2.0');
});
