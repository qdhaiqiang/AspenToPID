import test from 'node:test';
import assert from 'node:assert/strict';
import controls from '../src/cljs/aspen_to_pid/frontend/pfd-control-model.js';
import layer from '../src/cljs/aspen_to_pid/frontend/pfd-control-layer.js';

test('沿管线比例和法向偏移可在折线变化后重算，阀门保持在线上',()=>{
  const before=[{x:0,y:0},{x:100,y:0},{x:100,y:100}],after=[{x:20,y:30},{x:220,y:30},{x:220,y:130}];
  const valve=controls.project(before,{x:50,y:7},'valve');
  assert.equal(valve.offset,0);assert.equal(valve.distance,0.25);
  assert.deepEqual(controls.pointAt(after,valve.distance,valve.offset).point,{x:95,y:30});
  const instrument=controls.project(before,{x:50,y:-40},'instrument');
  assert.equal(instrument.offset,-40);assert.deepEqual(controls.pointAt(after,instrument.distance,instrument.offset).point,{x:95,y:-10});
  assert.equal(controls.project([{x:0,y:0},{x:0,y:0}],{x:2,y:3},'valve'),null);
});

test('仪表拖到折点附近后保存并重开不会切换法向',()=>{
  const path=[{x:0,y:0},{x:100,y:0},{x:100,y:100}];
  const anchor=controls.project(path,{x:110,y:-30},'instrument');
  const first=controls.pointAt(path,anchor.distance,anchor.offset).point;
  const reopened=controls.pointAt(path,JSON.parse(JSON.stringify(anchor)).distance,anchor.offset).point;
  const tinyReroute=controls.pointAt([{x:0,y:0},{x:100.000001,y:0},{x:100.000001,y:100}],anchor.distance,anchor.offset).point;
  assert.deepEqual(first,reopened);
  assert.ok(Math.hypot(first.x-tinyReroute.x,first.y-tinyReroute.y)<0.1,'折点正常微小变化不应使仪表跳到另一侧');
  assert.ok(Math.abs(first.y+30)<0.1);
});

test('候选阀门和仪表是有身份、物流绑定及审核状态的对象，信号有明确起止',()=>{
  const pid=controls.createCandidatePid(3);
  assert.equal(pid.source_version,3);assert.equal(pid.items.length,8);assert.equal(pid.signals.length,3);
  assert.ok(pid.items.every(item=>item.stream_id && (item.pfd_anchor || item.equipment_anchor) && item.status==='proposed'));
  assert.ok(pid.items.filter(i=>i.kind==='valve').every(i=>i.pfd_anchor.offset===0));
  for(const signal of pid.signals){assert.ok(pid.items.some(i=>i.id===signal.source_id));assert.ok(pid.items.some(i=>i.id===signal.target_id));assert.equal(signal.state,'draft');}
  assert.equal(layer.controlNode(pid.items[0]).data.entityKind,'pfd-control');
  for(const [id,stream] of [['dist-valve','DIST'],['bottom-valve','BOTTOM']]){
    const item=pid.items.find(i=>i.id===id);
    assert.equal(item.stream_id,stream);assert.equal(item.pfd_anchor.offset,0);
    assert.equal(pid.signals.some(signal=>signal.target_id===id),id==='dist-valve');
  }
  assert.ok(pid.signals.some(signal=>signal.source_id==='drum-lic' && signal.target_id==='dist-valve' && signal.state==='draft'));
  const valve=pid.items[0];
  assert.equal(layer.controlNode(valve).width,56);
  assert.equal(layer.controlNode(valve).attrs.actuator.d,'');
  assert.notEqual(layer.controlNode(valve,true).attrs.actuator.d,'');
  assert.match(layer.controlNode(valve).attrs.glyph.d,/4\.00,16\.00.*4\.00,40\.00/);
});

test('管线对象可换用客户图例图形，未知引用回退默认图形且数据不变',()=>{
  const pid=controls.createCandidatePid(3);
  const valve=pid.items[0],instrument=pid.items.find(i=>i.kind==='instrument');
  const defaultValve=layer.controlNode(valve).attrs.glyph.d;
  const ball={file:1,name:'球阀'};
  const ballNode=layer.controlNode({...valve,symbol:ball});
  assert.notEqual(ballNode.attrs.glyph.d,defaultValve);
  assert.ok(ballNode.attrs.glyph.d.startsWith('M '));
  assert.deepEqual(ballNode.data.symbol,ball);
  assert.equal(layer.controlNode({...valve,symbol:{file:1,name:'不存在'}}).attrs.glyph.d,defaultValve);
  assert.equal(layer.controlNode({...valve,symbol:{file:2,name:'球阀'}}).attrs.glyph.d===defaultValve,false,'图例二球阀应与截止阀不同');
  const defaultInstrument=layer.controlNode(instrument).attrs.glyph.d;
  assert.equal(defaultInstrument,'M 18 3 A 15 15 0 1 1 17.999 3');
  assert.notEqual(layer.controlNode({...instrument,symbol:{file:2,name:'手轮'}}).attrs.glyph.d,defaultInstrument);
  assert.equal(layer.controlNode({...instrument,symbol:null}).attrs.glyph.d,defaultInstrument);
});

test('旧图标升级读取当前管线位置，保留其他标注与旧图文字，缺失时不修改原稿',()=>{
  const annotations=controls.definitions.filter(def=>def.legacy).flatMap((def,i)=>[
    {id:def.legacy,kind:'polyline',points:[{x:20+i*10,y:-5},{x:40+i*10,y:5}]},
    {id:`${def.legacy}-label`,kind:'text',position:{x:1,y:1},text:`原标记${i}`}
  ]);
  annotations.push({id:'keep',kind:'text',position:{x:10,y:10},text:'用户文字'});
  const model={provenance:{notes:'典型连续精馏候选（待确认）'}},before=structuredClone(annotations);
  const routes={FEED:[{x:0,y:0},{x:200,y:0}], 'CAND-REFLUX':[{x:0,y:0},{x:200,y:0}],
    DIST:[{x:0,y:0},{x:200,y:0}], 'CAND-OVERHEAD':[{x:0,y:0},{x:200,y:0}]};
  const result=controls.upgradeLegacy(model,annotations,4,routes);
  assert.deepEqual(annotations,before);assert.equal(result.pid.source_version,4);
  assert.equal(result.pid.signals.some(s=>s.id==='drum-level-control'),false,'不能将旧图的流股标记擅自解释为设备测点');
  assert.deepEqual(result.annotations.map(a=>a.id),['keep']);
  assert.match(result.pid.items[0].note,/原标记0/);
  assert.throws(()=>controls.upgradeLegacy(model,annotations.filter(a=>a.id!=='candidate-feed-valve'),4,routes),/无法读取/);
});
