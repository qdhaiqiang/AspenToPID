import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import templates from '../src/cljs/aspen_to_pid/frontend/distillation-templates.js';
import candidate from '../src/cljs/aspen_to_pid/frontend/continuous-candidate.js';

const read = file => JSON.parse(readFileSync(new URL('../'+file, import.meta.url),'utf8'));
const {entries} = read('resources/knowledge/engineering-v1.json');

test('塔压方法按原文编号，说明和出处完整，只有内置结构进入浏览器模板',()=>{
  const methods=entries.filter(e=>e.category==='塔压控制');
  assert.equal(methods.length,19);
  assert.deepEqual(methods.map(e=>e.type),'1A 1A 1A 1A 1A 1A 2A+ 2A 3B 3B 3B 3B 3B 3D 3D 3E 3E 3E 3C'.split(' '));
  methods.forEach((item,i)=>{
    assert.equal(item.id,'DIST-PC-'+String(i+1).padStart(3,'0'));
    assert.ok(item.source.endsWith('Fig. '+(i+1)));
  });
  for(const item of entries) {
    for(const key of ['scope','pfd','pid','source','risk','title']) assert.ok(item[key].trim(),item.id);
    if(item.url) assert.equal(new URL(item.url).protocol,'https:');
  }
  assert.deepEqual(templates.signals,Object.fromEntries(entries.filter(e=>e.signal).map(e=>[e.id,e.signal])));
  assert.deepEqual(templates.trips,entries.filter(e=>e.trip).map(e=>e.trip));
});

test('两类连续精馏示例的实际回路都登记在库中，联锁来源逐项匹配',()=>{
  const witnessed=new Set();
  for (const path of ['project/t101-continuous','synthetic/methanol-water-30-99-simulation']) {
    const model=read('fixtures/'+path+'.json');
    const {pid}=candidate.candidateDefaults(model);
    for (const signal of pid.signals) {
      const key=[signal.id,signal.source_id,signal.target_id].join('/');
      assert.ok(Object.values(templates.signals).some(s=>s.join('/')===key),key);
      witnessed.add(key);
    }
    assert.deepEqual(pid.interlocks.map(r=>[r.id,r.cause,r.source_kind]),templates.trips.map(t=>[t[0],t[3],t[4]]));
    assert.ok(pid.signals.every(s=>s.state==='draft'));
  }
  assert.equal(witnessed.size,11);
});

test('结构化选型仅过滤新生成的塔顶模板，保留其他换热器和联锁',()=>{
  for(const path of ['project/t101-continuous','synthetic/methanol-water-30-99-simulation']){
    const model = read('fixtures/'+path+'.json');
    const tower = model.units.find(u=>u.type==='distillation-column').id;
    for (const cooling of ['air','evap','water',undefined]) {
      const review={tower,actor:'测试',source:'A1',...(cooling?{cooling}:{})};
      const fresh={...model,engineering_basis:{...model.engineering_basis,review}};
      const before=structuredClone(fresh);
      const {pid}=candidate.candidateDefaults(fresh);
      assert.deepEqual(fresh,before);
      assert.equal(pid.signals.some(s=>s.id==='overhead-pressure-control'),false);
      assert.equal(pid.utilities.some(u=>u.id==='candidate-cws'),cooling==='water');
      assert.equal(pid.interlocks.some(i=>i.id==='cooling-flow-l'),cooling==='water');
      assert.ok(pid.interlocks.some(i=>i.id==='column-pressure-hh'));
      assert.ok(pid.items.every(i=>!i.stream_id.startsWith('utility:') || pid.utilities.some(u=>'utility:'+u.id===i.stream_id)));
      assert.ok(pid.signals.every(s=>[s.source_id,s.target_id].every(id=>pid.items.some(i=>i.id===id))));
    }
    const {pid}=candidate.candidateDefaults({...model,engineering_basis:{utilities:'塔顶仅用空冷'}});
    assert.ok(!pid.utilities.some(u=>u.id==='candidate-cws'));
    if (path.startsWith('synthetic/')) assert.ok(pid.utilities.some(u=>u.fluid_code==='CWS'));
  }
});

test('国内标准日期、专业规则来源和新图供热约束',()=>{
  const cn = [...read('resources/knowledge/chemical-cn-v1.json').entries,...read('resources/knowledge/distillation-cn-v2.json').entries,...read('resources/knowledge/distillation-cn-p4.json').entries];
  assert.equal(cn.length,50);
  assert.equal(new Set(cn.map(r=>r.id)).size,50);
  assert.equal(cn.find(e=>e.id==='STD-16').effective,'2027-02-01');
  for(const entry of cn) {
    assert.ok(new URL(entry.url).protocol==='https:');
    for(const k of ['title','scope','source','risk','pfd','pid']) assert.ok(entry[k].trim());
  }
  const schema=read('schema/aspen-result.schema.json').properties.engineering_basis.properties.review.properties;
  assert.deepEqual(cn.filter(e=>e.effective).map(e=>e.id),schema.standards.items.enum.slice(-9));
  assert.deepEqual(cn.filter(e=>!e.effective && !['pattern','case','atlas'].includes(e.type)).map(e=>e.id),schema.professional.properties.records.items.properties.rule.enum);
  const model=read('fixtures/synthetic/methanol-water-30-99-simulation.json');
  for(const heat of ['cascade','direct','other']) {
    const profile={actor:'测试',source:'设计条件',tower:'column-01',cooling:'water',professional:{heat}};
    const pid=candidate.candidateDefaults({...model,engineering_basis:{review:profile}}).pid;
    assert.equal(pid.utilities.some(u=>u.id==='candidate-steam'),heat!=='other');
    assert.equal(pid.signals.some(s=>['bottom-tic','steam-fic'].includes(s.source_id)),false);
    assert.ok(pid.utilities.some(u=>u.id==='preheat-supply'));
    assert.ok(pid.interlocks.every(t=>t.effects.every(e=>e.kind!=='valve'||pid.items.some(i=>i.id===e.id))));
    assert.ok(pid.signals.every(s=>[s.source_id,s.target_id].every(id=>pid.items.some(i=>i.id===id))));
  }
});

test('选择回流操纵时新模板不抢占回流阀，不替代液位信号确认',()=>{
  const model=read('fixtures/synthetic/methanol-water-30-99-simulation.json');
  const original=candidate.candidateDefaults(model).pid;
  for(const inventory of ['distillate','reflux']){
    const review={tower:'column-01',cooling:'water',professional:{inventory},actor:'试验',source:'验证'};
    const pid=candidate.candidateDefaults({...model,engineering_basis:{review}}).pid;
    assert.equal(pid.signals.some(s=>s.source_id==='drum-lic'),false);
    assert.equal(pid.signals.some(s=>s.target_id==='reflux-valve'),inventory==='distillate');
    assert.deepEqual(pid.interlocks,original.interlocks);
  }
});
