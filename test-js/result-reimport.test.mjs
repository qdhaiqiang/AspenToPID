import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import reimport from '../src/cljs/aspen_to_pid/frontend/result-reimport.js';
import validation from '../src/cljs/aspen_to_pid/frontend/validation.js';
import flowsheet from '../src/cljs/aspen_to_pid/frontend/aspen-flowsheet-import.js';
const original=JSON.parse(fs.readFileSync('fixtures/synthetic/continuous-methanol-water-demo.json','utf8'));
const schema=JSON.parse(fs.readFileSync('schema/aspen-result.schema.json','utf8'));
const hash='a'.repeat(64);
test('逐字段预览，人工值默认不覆盖，来源和拓扑保留',()=>{
  const base=structuredClone(original),incoming=structuredClone(original);
  base.streams[0].temperature_k=300;base.streams[0].field_provenance={temperature_k:{origin:'manual',original_value:290,original_origin:'aspen-export'}};
  incoming.streams[0].temperature_k=310;incoming.streams[1].pressure_pa_abs=123000;
  const plan=reimport.prepare(base,incoming,hash), temp=plan.operations.find(x=>x.field==='temperature_k'), pressure=plan.operations.find(x=>x.field==='pressure_pa_abs');
  assert.equal(plan.structural.length,0);assert.equal(temp.protected,true);assert.equal(temp.selected,false);
  const result=reimport.apply(base,plan,[temp.key,pressure.key]);
  assert.equal(result.streams[0].temperature_k,310);assert.deepEqual(result.streams[0].to,base.streams[0].to);
  assert.equal(result.streams[0].field_provenance.temperature_k.original_json,'290');
  assert.match(result.streams[0].field_provenance.temperature_k.source_reference,/sha256:/);
  assert.equal(validation.createValidator(schema)(result).valid,true);assert.equal(base.streams[0].temperature_k,300);
});
test('拓扑变更阻止更新，缺失值保留，选择或草稿变化时拒绝',()=>{
  const base=structuredClone(original),incoming=structuredClone(original);base.streams[0].temperature_k=300;
  incoming.streams[0].temperature_k=null;incoming.streams[1].pressure_pa_abs=100000;
  let plan=reimport.prepare(base,incoming,hash);assert.equal(plan.unknown.length,1);
  assert.equal(reimport.apply(base,plan,[plan.operations[0].key]).streams[0].temperature_k,300);
  let changed=structuredClone(base);changed.streams[1].pressure_pa_abs=90000;
  assert.throws(()=>reimport.apply(changed,plan,[plan.operations[0].key]),/已变化/);
  assert.throws(()=>reimport.apply(base,plan,['feed|unknown']),/不在预览/);
  incoming.streams[0].to={unit_id:'column-01',port_id:'top'};
  plan=reimport.prepare(base,incoming,hash);assert.match(plan.structural.join(' '),/连接不同/);
  assert.throws(()=>reimport.apply(base,plan,[plan.operations[0].key]),/拓扑/);
});
test('不会用单个更新制造不平衡的合成数据',()=>{
  const incoming=structuredClone(original);incoming.streams[0].mass_flow_kg_h=101;
  const plan=reimport.prepare(original,incoming,hash);
  assert.throws(()=>reimport.apply(original,plan,[plan.operations[0].key]),/质量不平衡/);
});
test('结构差异列出端口增删与方向、连接的前后值，并阻止静默应用',()=>{
  const incoming=structuredClone(original);
  const ports=incoming.units[0].ports;
  ports.find(p=>p.id==='feed').direction='out';
  ports.splice(ports.findIndex(p=>p.id==='reflux'),1);
  ports.push({id:'new-port',direction:'in'});
  ports.push({id:'new-reflux',direction:'in'});
  incoming.streams[0].to={unit_id:'column-01',port_id:'new-port'};
  incoming.streams.find(s=>s.to?.port_id==='reflux').to.port_id='new-reflux';
  assert.equal(validation.createValidator(schema)(incoming).valid,true);
  const plan=reimport.prepare(original,incoming,hash);
  assert.ok(plan.structural.some(x=>x.includes('删除端口 reflux')));
  assert.ok(plan.structural.some(x=>x.includes('新增端口 new-port')));
  assert.ok(plan.structural.some(x=>x.includes('端口 feed 方向不同：in → out')));
  assert.ok(plan.structural.some(x=>x.includes('column-01/feed → column-01/new-port')));
  assert.equal(plan.other.find(x=>x.label.includes('新增端口 column-01/new-port')).after.direction,'in');
  assert.equal(plan.other.find(x=>x.label.includes('缺少端口 column-01/reflux')).after_missing,true);
  assert.throws(()=>reimport.apply(original,plan,[]),/拓扑/);
});
test('结构预览保留新增和缺少对象的完整数据与所在位置，不应用变更',()=>{
  const incoming=structuredClone(original);
  const removed=incoming.units.pop();
  incoming.units.unshift({...structuredClone(removed),id:'new-unit',name:'新设备'});
  for (const stream of incoming.streams) for (const side of ['from','to'])
    if (stream[side]?.unit_id===removed.id) stream[side].unit_id='new-unit';
  assert.equal(validation.createValidator(schema)(incoming).valid,true);
  const plan=reimport.prepare(original,incoming,hash);
  const added=plan.other.find(item=>item.label==='新增设备 new-unit（新文件第 1 项）');
  const missing=plan.other.find(item=>item.label.includes(`缺少设备 ${removed.id}`));
  assert.deepEqual(added.after,incoming.units[0]);
  assert.deepEqual(missing.before,removed);
  assert.equal(added.before,null);
  assert.equal(missing.after,null);
  assert.equal(added.before_missing,true);
  assert.equal(missing.after_missing,true);
  assert.throws(()=>reimport.apply(original,plan,[]),/拓扑/);
  assert.equal(original.units.some(unit=>unit.id==='new-unit'),false);
});
test('重导入列出设计条件、端口图例绑定与工程说明差异但不应用',()=>{
  const incoming=structuredClone(original);
  incoming.engineering_basis={utilities:'冷却水依据待核对'};
  incoming.drawing_rules={require_equipment_tags:true};
  incoming.units[0].design_conditions={pressure_pa_abs:{value:120000,source_reference:'人工输入'}};
  incoming.units[0].ports[0].symbol_binding={symbol_id:'symbol-a',port_id:'port-a'};
  const plan=reimport.prepare(original,incoming,hash);
  for (const field of ['工程依据说明','项目绘图规则','design_conditions','symbol_binding'])
    assert.ok(plan.other.some(item=>item.label.includes(field)),field);
  assert.equal(plan.operations.length,0);
  assert.equal(original.units[0].design_conditions,undefined);
});
test('重导入影响包括没有 P&ID 候选的独立图页，并排除其他案例',()=>{
  const sheet=(id,caseId,items=[])=>({id,title:id,snapshot:{case:{case_id:caseId,streams:[{id:'feed'}]},pid:{items}}});
  const book={sheets:[sheet('active','c'),sheet('plain','c'),sheet('pid','c',[{stream_id:'feed'}]),sheet('other','x')]};
  assert.deepEqual(reimport.otherPageImpacts(book,'c','active',['feed']),[
    {id:'plain',title:'plain',stream_count:1,candidate_count:0},
    {id:'pid',title:'pid',stream_count:1,candidate_count:1},
  ]);
  assert.deepEqual(reimport.otherPageImpacts(book,'c','active',[]),[]);
});
test('跨页逐字段预览区分一致、已更新、冲突和缺失并保护人工来源',()=>{
  const make=(id,streams)=>({id,title:id,snapshot:{case:{case_id:'c',streams}}});
  const stream=(id,value,origin)=>({id,temperature_k:value,field_provenance:{temperature_k:{origin}}});
  const pages={sheets:[make('a',[]),make('same',[stream('s',300,'manual')]),make('done',[stream('s',320,'imported')]),
    make('conflict',[stream('s',310,'manual')]),make('missing',[])]};
  const result=reimport.otherPageFieldImpacts(pages,'c','a',[{id:'s',field:'temperature_k',before:300,after:320}]);
  assert.deepEqual(result.map(page=>page.changes[0].status),['matches-base','already-applied','conflict','missing']);
  assert.equal(result[0].changes[0].protected,true);
  assert.equal(result[1].changes[0].protected,false);
  assert.equal(result[2].changes[0].current,310);
  assert.equal(result[3].changes[0].current,null);
});
test('跨页预览即使工况一致也指出端口或连接结构差异',()=>{
  const other=structuredClone(original);
  const operation={id:original.streams[0].id,field:'temperature_k',before:original.streams[0].temperature_k,after:310};
  other.units[0].ports.push({id:'new-port',direction:'in'});
  other.streams[0].to.port_id='new-port';
  const book={sheets:[{id:'other',title:'另一个图页',snapshot:{case:other}}]};
  const result=reimport.otherPageFieldImpacts(book,original.case_id,'active',[operation],original);
  assert.equal(result[0].changes[0].status,'matches-base');
  assert.ok(result[0].structural.some(item=>item.includes('新增端口 new-port')));
  assert.ok(result[0].structural.some(item=>item.includes('连接不同')));
  assert.deepEqual(original.streams[0].to.port_id,'feed');
});
test('工艺变化重置当前页全部已决定候选，避免与服务端状态约束冲突',()=>{
  const original={source_version:2,items:[{id:'a',stream_id:'s1',status:'confirmed',reviewer:'A'},
    {id:'b',stream_id:'s2',status:'rejected',reviewer:'B'},{id:'c',stream_id:'s2',status:'proposed',reviewer:null}]};
  const next=reimport.invalidatePageDecisions(original);
  assert.deepEqual(next.items.map(x=>x.status),['needs-review','needs-review','proposed']);
  assert.equal(next.items[0].reviewer,null);
  assert.equal(next.items[1].reviewer,null);
  assert.equal(original.items[0].status,'confirmed');
  assert.equal(reimport.invalidatePageDecisions(null),null);
});
test('多设备交换文件保留输入路径和原始温度单位',()=>{
  const source=JSON.parse(fs.readFileSync('fixtures/import/synthetic-flowsheet.json','utf8'));
  const base=flowsheet.mapFlowsheet(source,'b'.repeat(64));
  source.streams[0].temperature={value:25,unit:'C'};
  const incoming=flowsheet.mapFlowsheet(source,hash),plan=reimport.prepare(base,incoming,hash,'flowsheet');
  const op=plan.operations.find(x=>x.field==='temperature_k');
  const result=reimport.apply(base,plan,[op.key]), ref=result.streams[0].field_provenance.temperature_k.source_reference;
  assert.equal(result.streams[0].temperature_k,298.15);
  assert.match(ref,/\/streams\/0\/temperature/);assert.match(ref,/"unit":"C"/);
  assert.equal(validation.createValidator(schema)(result).valid,true);
});
test('重导入的字段来源指向新文件重排后的实际数组位置',()=>{
  const incoming=structuredClone(original);
  const target=incoming.streams[0];
  target.temperature_k=310;
  incoming.streams.reverse();
  const index=incoming.streams.findIndex(stream=>stream.id===target.id);
  const plan=reimport.prepare(original,incoming,hash);
  const op=plan.operations.find(item=>item.id===target.id && item.field==='temperature_k');
  const result=reimport.apply(original,plan,[op.key]);
  const reference=result.streams.find(stream=>stream.id===target.id).field_provenance.temperature_k.source_reference;
  assert.ok(reference.includes(`/streams/${index}/temperature_k`));
  assert.equal(incoming.streams[index].temperature_k,310);
});
test('重新导入检查实际读取字节数而非只依赖文件声明',async()=>{
  const file={size:1,arrayBuffer:async()=>new ArrayBuffer(2*1024*1024+1)};
  await assert.rejects(()=>reimport.readFile(file,original,schema),/2 MB/);
});
