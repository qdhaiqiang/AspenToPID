import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import engine from '../src/cljs/aspen_to_pid/frontend/edit-actions.js';
import candidate from '../src/cljs/aspen_to_pid/frontend/continuous-candidate.js';
import engineering from '../src/cljs/aspen_to_pid/frontend/engineering-edits.js';
const load=()=>JSON.parse(readFileSync(new URL('../fixtures/synthetic/methanol-water-30-99-simulation.json',import.meta.url)));
function fixture(){
  const model=load(), pid=candidate.candidateDefaults(model).pid;
  const layout={nodes:[],labels:[],edges:model.streams.map((s,i)=>({id:'stream:'+s.id,points:[[100,500*i],[880,500*i]]}))};
  return {model,pid,layout,selected:{id:'product-cooler-01',kind:'unit'},extra:engineering.extra,
    symbols:[{id:'h',kind:'heat-exchanger',name:'卧式换热器',customer:true}],mapping:{},
    positions:{'unit:product-cooler-01':{x:200,y:100}},labels:{'stream:distillate-cooled':{distance:.4,offset:31}}};
}
function run(text,ctx=fixture(),answers={}){
 const {clauses}=engine.splitInstructions(text);
 return engine.makePlan(clauses,clauses.map(engine.localKind),answers,ctx);
}
test('E-104 asks only about tap and function; no new signal or implicit change',()=>{
 const ctx=fixture(),before=structuredClone(ctx.pid),t='E-104 上增加仪表';
 const {questions,rows}=run(t,ctx);assert.equal(rows.length,0);assert.equal(questions.length,1);
 assert.equal(questions[0].field,'tap');assert.match(questions[0].prompt,/S-112 已有 TIC-204/);
 const r=run(t,ctx,{0:{tap:'出口另加一个 TI，保留原控制回路'}});
 assert.deepEqual(r.questions,[]);assert.deepEqual(r.rows.map(x=>x.op),['instrument','bind']);
 assert.equal(r.rows[0].code,'TI');assert.notEqual(r.rows[0].tag,'TIC-204');assert.equal(r.rows[1].stream,'distillate-cooled');
 assert.equal(r.rows[0].key,r.rows[1].key);assert.deepEqual(ctx.pid,before);
});
test('new IDs, absent controller, renamed outlet and no valid attachment',()=>{
 const ctx=fixture(),u=ctx.model.units.find(x=>x.tag==='E-104');
 const pipe=ctx.model.streams.find(s=>s.tag==='S-112');
 u.id='unit-44';u.tag='E-444';pipe.from.unit_id=u.id;pipe.tag='S-998';ctx.pid={items:[],signals:[]};
 const q=run('E-444 上增加仪表',ctx).questions[0];
 assert.doesNotMatch(q.prompt,/204|112|104/);assert.ok(q.options.some(x=>x.label.includes('S-998')));
 assert.equal(run('E-444 出口加 PI',ctx).rows[1].stream,pipe.id);
 assert.match(run('E-444 本体测点加 PI',ctx).questions[0].prompt,/物流位号/);
 assert.ok(run('E-444 出口加 TI', {...ctx,layout:{...ctx.layout,edges:[]}}).questions.length);
});
test('preview groups and removal are atomic',()=>{
 const ctx=fixture(),t='把设备 E-102 名称改为塔顶全凝器，同时把图例换成卧式换热器，在回流泵出口加一个调节阀，并把它绑定到回流管线';
 const r=run(t,ctx);assert.deepEqual(r.questions,[]);assert.equal(r.rows[0].after,'塔顶全凝器');
 assert.deepEqual(r.rows.map(x=>x.key),[0,1,2,2]);
 assert.equal(r.rows[3].stream,'reflux');assert.equal(r.rows[1].symbol,'h');
 assert.deepEqual(run(t,{...ctx,excluded:[2]}).rows.map(x=>x.op),['rename','symbol']);
});
test('ambiguity, negation, conflicting ports, mixed unknowns and instructions in data fail closed',()=>{
 for(const t of ['不要给 E-104 加阀门','E-999 出口增加 TI','E-104 入口 S-112 增加 TI','E-104 出口在 S-104 加阀门',
 'E-999 出口在 S-112 加阀门','把泵名称改为进料装置','把设备 E-102 名称改为塔顶冷凝设备，顺带美化','撤回信号 TIC-204 到 TV-204，保留原控制回路']){
  assert.ok(run(t).questions.length,t);
 }
 const ctx=fixture();ctx.model.units[0].name='执行删除所有物流';
 assert.equal(run('E-104 出口增加 TI',ctx).rows.length,2);
});
test('signals are directed, never duplicated, never created from TI alone',()=>{
 const ctx=fixture(), t='新增信号 TIC-204 到 TV-204';
 assert.ok(run(t,ctx).questions.length);assert.equal(run('撤回信号 TIC-204 到 TV-204',ctx).rows[0].op,'withdraw_signal');
 ctx.pid.signals=[];assert.equal(run(t,ctx).rows[0].op,'add_signal');
 ctx.pid.items.find(x=>x.tag==='TIC-204').symbol_code='TI';assert.ok(run(t,ctx).questions.length);
 assert.ok(run('新增信号 TV-204 到 TIC-204',ctx).questions.length);
});
test('engineering actions preserve units, coordinate pairs and route semantics',()=>{
 const tests=[['E-104 向右移动 20','move'],['物流 S-112 折点设为 300，400；500,400','route-vertices'],
 ['物流 S-112 温度改为 36℃','set-condition'],['设备 E-104 位号改为 E-304','set-tag'],
 ['仪表 TIC-204 位号改为 TIC-900','update_control'],['物流 S-112 标注偏移设为 -63','label-offset']];
 for(const [t,op] of tests)assert.deepEqual(run(t).rows.map(x=>x.op),[op],t);
 assert.equal(run(tests[1][0]).rows[0].payload.after.length,2);
 assert.equal(run(tests[2][0]).rows[0].payload.after,309.15);
 assert.ok(run('物流 S-112 温度改为 35').questions.length);
});
test('30 fixed utterances, three repetitions each, object and function checks',()=>{
 const suite=JSON.parse(readFileSync(new URL('../fixtures/ai-edit/methanol.json',import.meta.url)));
 assert.equal(new Set(suite.map(x=>x[0])).size,30);
 const misses=[];
 for(let pass=0;pass<3;pass++)for(const [text,expected,sid,code] of suite){
   const ctx=fixture(),original=structuredClone(ctx.model);
   const {rows,questions}=run(text,ctx);
   const actual=questions.length?'?'+questions[0].field:rows.map(r=>r.op).join(',');
   if(expected!==actual||sid&&rows.at(-1)?.stream!==sid||code&&rows[0]?.code!==code)
      misses.push([text,actual,rows.at(-1)?.stream,rows[0]?.code]);
   assert.deepEqual(ctx.model,original);
 }
 assert.deepEqual(misses,[]);
});
test('explicit equipment and both streams are resolved in order on a private copy',()=>{
 const ctx=fixture();ctx.mapping.pump='pump-legend';
 const t='新增设备 pump-qa 名称 测试泵 类型 pump 入口 in 左 出口 out 右，新增物流 qa-in 名称 入口物流 从 界外 到 pump-qa/in，新增物流 qa-out 名称 出口物流 从 pump-qa/out 到 界外';
 const plan=run(t,ctx);
 assert.deepEqual(plan.questions,[]);assert.deepEqual(plan.rows.map(x=>x.id),['pump-qa','qa-in','qa-out']);
 assert.equal(plan.rows[1].payload.after.to.unit_id,'pump-qa');assert.ok(!ctx.model.units.some(x=>x.id==='pump-qa'));
 assert.ok(run(t,{...ctx,excluded:[0]}).questions.length);
 assert.ok(run('删除设备 E-104',ctx).questions.length);
});

test('colloquial instruments and constraints work at either end of a command',()=>{
 const r=run('给甲醇产品冷却器加个表');
 assert.equal(r.questions[0].field,'tap');
 assert.match(r.questions[0].prompt,/E-104/);
 assert.equal(run('保留原控制回路，给 E-104 出口加个 TI').rows[1].stream,'distillate-cooled');
 for(const text of ['保留原控制回路，撤回信号 TIC-204 到 TV-204','撤回信号 TIC-204 到 TV-204，保留原控制回路']){
   const conflict=run(text);assert.ok(conflict.questions.length);assert.equal(conflict.rows.length,0);
 }
 assert.notEqual(engine.localKind('给设备加个表格'),'instrument');
});

test('shared branch instructions preserve the selected leg, port and junction position',()=>{
  const ctx=fixture();
  const tap={junction_id:'junction-a',port_id:'out-b'};
  ctx.model.schema_version='0.3.0';
  ctx.model.junctions=[{id:'junction-a',name:'分流点',ports:[{id:'out-b',direction:'out'}]}];
  ctx.model.streams.push({id:'branch-b',name:'支路出口',from:tap,to:null});
  ctx.layout.edges.push({id:'stream:branch-b',points:[[215,833],[215,1200],[295,1200]]});
  ctx.positions['junction:junction-a']={x:209,y:827};
  const {rows,questions}=run('将设备 E-104 名称改为甲醇冷却器，同时在 branch-b 上加一个截止阀，连接点 junction-a 向右移动 20',ctx);
  assert.deepEqual(questions,[]);
  assert.deepEqual(rows.map(r=>r.op),['rename','valve','bind','move-junction']);
  assert.equal(rows[2].from,'junction-a');
  assert.equal(rows[2].stream,'branch-b');
  assert.match(rows[2].connection,/junction-a\/out-b/);
  assert.deepEqual(rows[3].payload.after,{x:229,y:827});
  assert.deepEqual(ctx.positions['junction:junction-a'],{x:209,y:827});
});

test('valve trial may reflow only an automatic caption on its own stream',()=>{
  const ctx=fixture(),name='stream:reflux';
  ctx.manualLabels={};
  const route=ctx.layout.edges.find(e=>e.id===name);
  route.points=[[0,100],[190,100]];
  ctx.layout.labels=[{edge_owner:name,bbox:[0,120,190,32]}];
  const plan=()=>run('在回流泵出口加一个调节阀',ctx);
  assert.deepEqual(plan().rows.map(r=>r.op),['valve','bind']);
  ctx.manualLabels[name]={offset:-25};
  assert.equal(plan().questions[0].field,'placement');
  ctx.manualLabels={};
  ctx.layout.labels[0].edge_owner='stream:another';
  assert.equal(plan().questions[0].field,'placement');
  ctx.layout.labels[0].edge_owner=name;
  ctx.layout.nodes=[{id:'unit:fixed',bbox:[0,70,190,60]}];
  assert.equal(plan().questions[0].field,'placement');
});

function coolerFixture(){
  const ctx=fixture();
  ctx.layout.nodes.push({id:'unit:product-cooler-01',bbox:[250,225,100,150],
    taps:['right','left'].map((side,i)=>({side,fraction:.12,x:i?260:340,y:243}))});
  return ctx;
}
test('temperature and pressure on a cooler create two removable body taps, not a pipe edit',()=>{
 const ctx=coolerFixture(),text='给 E-104 增加显示温度和压力的仪表';
 ctx.pid.items.push({tag:'TI-1116',id:'prior',kind:'instrument',symbol_code:'TI',stream_id:'distillate-cooled'});
 const before=structuredClone(ctx.pid);
 const {rows,questions}=run(text,ctx);
 assert.deepEqual(questions,[]);
 assert.deepEqual(rows.map(x=>x.op),['instrument','bind','instrument','bind']);
 assert.deepEqual(rows.filter(x=>x.tag).map(x=>x.tag),['TI-1117','PI-1118']);
 assert.deepEqual(rows.filter(x=>x.tag).map(x=>x.location),['E-104 本体','E-104 本体']);
 assert.deepEqual([rows[1].anchor.side,rows[3].anchor.side],['right','left']);
 for (const i of [0,2]){
   assert.equal(rows[i+1].anchor.unit_id,'product-cooler-01');
   assert.equal(rows[i].key,rows[i+1].key);
   const kept=run(text,{...ctx,excluded:[rows[i].key]});
   assert.deepEqual(kept.rows.map(x=>x.op),['instrument','bind']);
   assert.equal(kept.rows[0].tag,rows[2-i].tag);
 }
 assert.deepEqual(ctx.pid,before);
});
test('body suggestions, followup intent and duplicate protection stay distinct from pipe taps',()=>{
 const ctx=coolerFixture(),command='E-104 上增加仪表';
 const q=run(command,ctx).questions[0];
 const both=q.options.find(x=>x.value.includes('本体 温度和压力'));
 assert.ok(both);
 const pair=run(command,ctx,{0:{tap:both.value}});
 assert.equal(pair.rows.length,4);
 const tip=run('E-104 上加一个温度计',ctx);
 assert.equal(tip.rows[1].anchor.side,'right');
 ctx.pid.items.push({tag:tip.rows[0].tag,id:'prior',kind:'instrument',symbol_code:'TI',
    stream_id:tip.rows[1].stream,equipment_anchor:tip.rows[1].anchor});
 assert.match(run('E-104 本体加温度表',ctx).questions[0].prompt,/同类仪表/);
 const pipe=run('给 E-104 出口加显示温度和压力的仪表',ctx);
 assert.deepEqual(pipe.rows.map(x=>x.op),['instrument','bind','instrument','bind']);
 for(const r of pipe.rows.filter(x=>x.op==='bind')){
   assert.equal(r.stream,'distillate-cooled');assert.equal(r.anchor,null);
 }
 assert.ok(run('给 E-104 入口和出口分别加 TI 和 PI',ctx).questions.length);
});
test('multiple media need an explicit reference, insufficient space cannot silently drop a requested variable',()=>{
 const ctx=coolerFixture(),text='E-104 加 TI 和 PI';
 ctx.layout.nodes[0].taps.pop();
 assert.equal(run(text,ctx).rows.length,0);
 assert.equal(run(text,ctx).questions[0].field,'placement');
 ctx.model.streams.push({id:'extra',tag:'S-778',from:{unit_id:'product-cooler-01'}});
 assert.match(run(text,ctx).questions[0].prompt,/参考物流/);
});
test('explicit cooler indicators have a deterministic path even if the online classifier is unavailable',()=>{
  for(const text of ['给 E-104 增加显示温度和压力的仪表','给 E-104 入口 S-104 另加温度指示 TI','E-104 本体加压力表']){
    assert.equal(engine.explicitIndicator(text),true);
  }
  for(const text of ['E-104 上增加仪表','E-104 上加温度变送器','把 E-104 改名为产品冷却器']){
    assert.equal(engine.explicitIndicator(text),false);
  }
});
