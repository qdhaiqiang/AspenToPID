import test from 'node:test';
import assert from 'node:assert/strict';
import bulk from '../src/cljs/aspen_to_pid/frontend/bulk-proposal.js';
import preview from '../src/cljs/aspen_to_pid/frontend/proposal-preview.js';

test('框选设备平移保留相对坐标并拒绝含糊和越界指令',()=>{
 const model={units:[{id:'a'},{id:'b'}],streams:[]},p={'unit:a':{x:10,y:20},'unit:b':{x:100,y:50}},s={'unit:a':{width:20,height:20},'unit:b':{width:20,height:20}},snapshot=structuredClone({model,p,s});
 for(const [text,dx,dy] of [['请把选中的设备整体向右移动 50 个画布单位。',50,0],['将框选设备同时往上挪 20 像素',0,-20],['把选中的设备整体向左移 5',-5,0],['把选中的设备同时往下挪动 5',0,5]]){
  const plan=bulk.propose(text,model,['b','a'],p,s);for(const id of ['a','b'])assert.deepEqual(plan.after[`unit:${id}`],{x:p[`unit:${id}`].x+dx,y:p[`unit:${id}`].y+dy});assert.match(bulk.describe(plan.arrangement),/整体向/);
 }
 for(const text of ['不要把选中的设备整体向右移动 50','把选中的设备整体向右移动','把选中的设备整体向右移动 50 mm','把选中的设备整体向右移动 10001','把选中的设备整体向右移动 0','把所有设备整体向右移动 50','把选中的设备向右移动 50'])assert.equal(bulk.operation(text),null,text);
 assert.throws(()=>bulk.propose('把选中的设备整体向右移动 50',model,['a'],p,s),/至少选择两台/);
 assert.throws(()=>bulk.propose('把选中的设备整体向右移动 50',model,['a','b'],{...p,'unit:a':{x:999990,y:20}},s),/超出范围/);
 assert.deepEqual({model,p,s},snapshot);
});

test('框选设备排列提案仅改变图面坐标，并报告相关物流和目标碰撞',()=>{
 const model={units:[{id:'a',name:'塔'},{id:'b',name:'罐'},{id:'c',name:'泵'}],streams:[{id:'s',from:{unit_id:'a'},to:{unit_id:'c'}}]};
 const positions={'unit:a':{x:10,y:20},'unit:b':{x:100,y:50},'unit:c':{x:10,y:60}},sizes={'unit:a':{width:20,height:20},'unit:b':{width:20,height:20},'unit:c':{width:20,height:20}};
 const copy=structuredClone({model,positions,sizes}),p=bulk.propose('请把选中的设备左对齐。',model,['b','a'],positions,sizes);
 assert.deepEqual(p.ids,['a','b']);assert.deepEqual(p.after['unit:b'],{x:10,y:50});
 const impact=preview.affected(p,model,{},null,positions,sizes);
 assert.deepEqual(impact.streams.map(s=>s.id),['s']);assert.ok(impact.overlaps.some(x=>x.id==='c'));
 assert.deepEqual({model,positions,sizes},copy);
 assert.equal(bulk.operation('不要把选中的设备左对齐'),null);
 assert.throws(()=>bulk.propose('把选中的设备水平等间距',model,['a','b'],positions,sizes),/至少需要三台/);
 assert.throws(()=>bulk.propose('把选中的设备左对齐',model,['a','missing'],positions,sizes),/重新框选/);
 assert.throws(()=>bulk.propose('把选中的设备左对齐',model,['a','a'],positions,sizes),/选择无效/);
 assert.deepEqual(bulk.propose('把选中的设备顶部对齐',model,['a','b'],positions,sizes).after['unit:b'],{x:100,y:20});
 const spread={'unit:a':{x:0,y:0},'unit:b':{x:35,y:50},'unit:c':{x:120,y:120}};
 assert.equal(bulk.propose('把选中的设备水平等间距',model,['a','b','c'],spread,sizes).after['unit:b'].x,60);
 assert.equal(bulk.propose('把选中的设备垂直等间距',model,['a','b','c'],spread,sizes).after['unit:b'].y,60);
 assert.equal(bulk.operation('把选中的设备对齐'),null);
 const boundaryModel={...model,streams:[...model.streams,{id:'out',tag:'111',name:'产品',from:{unit_id:'c'},to:null}]};
 const boundaryPositions={...positions,'boundary:out:out':{x:5,y:55}},boundarySizes={...sizes,'boundary:out:out':{width:40,height:20}};
 const boundaryImpact=preview.affected(p,boundaryModel,{},null,boundaryPositions,boundarySizes);
 assert.ok(boundaryImpact.overlaps.some(x=>x.id==='boundary:out:out'&&x.name.includes('111')));
 const single=preview.affected({operation:'move',kind:'unit',id:'b',after:{x:10,y:50}},boundaryModel,{},null,boundaryPositions,boundarySizes);
 assert.ok(single.overlaps.some(x=>x.id==='boundary:out:out'));
});
