import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import editor from '../src/cljs/aspen_to_pid/frontend/model-editor.js';
import proposal from '../src/cljs/aspen_to_pid/frontend/change-proposal.js';
import {createValidator} from '../scripts/case-validation.mjs';
const model=JSON.parse(await readFile('fixtures/synthetic/continuous-methanol-water-demo.json','utf8'));
const validate=createValidator(JSON.parse(await readFile('schema/aspen-result.schema.json','utf8')));
const mapping={other:'other-symbol'};
const unit={action:'add-unit',id:'extra-1',name:'测试设备',type:'other',ports:[{id:'in',direction:'in',side:'left'},{id:'out',direction:'out',side:'right'}]};
const stream={action:'add-stream',id:'extra-stream',name:'测试物流',from:null,to:{unit_id:'extra-1',port_id:'in'}};
test('明确设备端口、人工来源和物流连接，并阻止悬空引用与端口占用',()=>{
 const a=editor.applyEdit(model,null,mapping,unit); assert.equal(validate(a).valid,true); assert.equal(a.units.at(-1).field_provenance.type.origin,'manual');
 const b=editor.applyEdit(a,null,mapping,stream); assert.equal(validate(b).valid,true);assert.equal(b.streams.at(-1).mass_flow_kg_h,null);
 assert.throws(()=>editor.applyEdit(b,null,mapping,{action:'delete-unit',id:'extra-1'}),/仍连接物流/);
 assert.throws(()=>editor.applyEdit(b,null,mapping,{...stream,id:'extra-stream-2'}),/占用/);
 assert.throws(()=>editor.applyEdit(b,null,mapping,{action:'delete-port',unit_id:'extra-1',id:'in'}),/仍连接物流/);
 assert.throws(()=>editor.applyEdit(b,{items:[{stream_id:'extra-stream'}]},mapping,{action:'delete-stream',id:'extra-stream'}),/P&ID/);
 const c=editor.applyEdit(b,null,mapping,{action:'delete-stream',id:'extra-stream'});
 const d=editor.applyEdit(c,null,mapping,{action:'delete-unit',id:'extra-1'});assert.equal(validate(d).valid,true);
});
test('自然语言明确新增和删除生成同一工艺编辑并进行端口校验',()=>{
 const plan=proposal.proposeChange('新增设备 extra-1 名称 测试设备 类型 other 入口 in 左 出口 out 右',model,{}, {},{mapping});
 assert.equal(plan.operation,'add'); const a=editor.applyEdit(model,null,mapping,plan.edit);
 const link=proposal.proposeChange('新增物流 extra-stream 名称 测试物流 从 界外 到 extra-1/in',a,{}, {},{mapping});
 const b=editor.applyEdit(a,null,mapping,link.edit);assert.equal(b.streams.at(-1).to.port_id,'in');
 assert.throws(()=>proposal.proposeChange('删除设备 extra-1',b,{}, {},{mapping}),/仍连接/);
 const del=proposal.proposeChange('删除物流 extra-stream',b,{}, {},{mapping});assert.equal(del.edit.action,'delete-stream');
 assert.throws(()=>proposal.proposeChange('新增物流 other-s 名称 进料 从 界外 到 extra-1/in',b,{}, {},{mapping}),/占用/);
});

test('图面线条和工艺物流的自然语言操作保持分离',()=>{
 const plan=proposal.proposeChange('画线 从 100,100 到 300,200',model,{}, {},{mapping});
 assert.equal(plan.kind,'annotation'); assert.deepEqual(plan.after,[{x:100,y:100},{x:300,y:200}]);
 assert.throws(()=>proposal.proposeChange('画线 从 100,100 到 100,100',model,{}, {},{mapping}),/坐标无效/);
 const ann={id:'mark-1',kind:'polyline',points:plan.after};
 assert.equal(proposal.proposeChange('删除图面线条 mark-1',model,{}, {},{annotations:[ann]}).edit.action,'delete-annotation');
});

test('自然语言图面线条移动只生成待确认提案并检查坐标',()=>{
 const item={id:'mark-1',kind:'polyline',points:[{x:10,y:20},{x:30,y:40}]};
 const ctx={annotations:[item]},before=structuredClone(ctx);
 const plan=proposal.proposeChange('把图面线条 mark-1 向右移动 50',model,{}, {},ctx);
 assert.equal(plan.operation,'move-annotation');assert.deepEqual(plan.before,item);
 assert.deepEqual(plan.after,[{x:60,y:20},{x:80,y:40}]);assert.deepEqual(ctx,before);
 assert.throws(()=>proposal.proposeChange('把图面线条 mark-1 向右移动 0',model,{}, {},ctx),/距离/);
 assert.throws(()=>proposal.proposeChange('把图面线条 missing 向右移动 5',model,{}, {},ctx),/未找到/);
 assert.throws(()=>proposal.proposeChange('把图面线条 mark-1 向右移动 10001',model,{}, {},ctx),/距离/);
});

test('自然语言按准确设备名称移动，不猜测重复名称',()=>{
 const copy=structuredClone(model),item=copy.units[0];item.name='合成精馏塔';
 const positions={[`unit:${item.id}`]:{x:10,y:20}};
 assert.deepEqual(proposal.proposeChange('把合成精馏塔向右移动 50',copy,positions).after,{x:60,y:20});
 assert.deepEqual(proposal.proposeChange('将设备 合成精馏塔 向上移动 10',copy,positions).after,{x:10,y:10});
 copy.units[1].name='合成精馏塔';assert.throws(()=>proposal.proposeChange('把合成精馏塔向右移动 50',copy,positions),/多个对象/);
 assert.throws(()=>proposal.proposeChange('把精馏塔向右移动 50',copy,positions),/没有找到/);
});

test('自然语言按准确对象名称改名，重名时拒绝',()=>{
 const copy=structuredClone(model);copy.units[0].name='合成精馏塔';
 const plan=proposal.proposeChange('把设备 合成精馏塔的名称改为 新塔',copy,{});
 assert.equal(plan.id,copy.units[0].id);assert.equal(plan.before,'合成精馏塔');assert.equal(plan.after,'新塔');
 copy.units[1].name='合成精馏塔';assert.throws(()=>proposal.proposeChange('把设备 合成精馏塔的名称改为 新塔',copy,{}),/多个对象/);
});

test('自然语言文字移动和修改保留原快照并拒绝无效目标',()=>{
 const item={id:'text-1',kind:'text',position:{x:10,y:20},text:'原文字'},ctx={annotations:[item]},before=structuredClone(ctx);
 const moved=proposal.proposeChange('把图面文字 text-1 向上移动 30',model,{}, {},ctx);
 assert.deepEqual(moved.after,{x:10,y:-10});assert.deepEqual(moved.before,item);
 const changed=proposal.proposeChange('把图面文字 text-1 的内容改为 新文字',model,{}, {},ctx);
 assert.equal(changed.after,'新文字');assert.deepEqual(ctx,before);
 assert.throws(()=>proposal.proposeChange('把图面文字 absent 向上移动 2',model,{}, {},ctx),/未找到/);
 assert.throws(()=>proposal.proposeChange('把图面文字 text-1 的内容改为 原文字',model,{}, {},ctx),/没有变化/);
 assert.throws(()=>proposal.proposeChange('把图面文字 text-1 向左移动 0',model,{}, {},ctx),/距离/);
});
