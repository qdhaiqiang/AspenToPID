import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import planner from '../src/cljs/aspen_to_pid/frontend/edit-actions.js';
import legacy from '../src/cljs/aspen_to_pid/frontend/change-proposal.js';

const model=JSON.parse(readFileSync(new URL('../fixtures/synthetic/methanol-water-30-99-simulation.json',import.meta.url)));
const symbols=[
  {id:'horizontal',name:'卧式换热器',kind:'heat-exchanger'},
  {id:'customer-horizontal',name:'卧式换热器',kind:'heat-exchanger',customer:true},
  {id:'vertical',name:'立式换热器',kind:'heat-exchanger'}
];
const layout={nodes:[],labels:[],edges:model.streams.map((stream,i)=>({
  id:'stream:'+stream.id,points:[[0,i*130],[800,i*130]]
}))};
const context={model,symbols,layout,mapping:{'heat-exchanger':'vertical'},pid:{items:[]}};
function plan(text, answers={}, kinds, ctx=context) {
  const {clauses}=planner.splitInstructions(text);
  return planner.makePlan(clauses,kinds||clauses.map(planner.localKind),answers,ctx);
}
test('rename and symbol each get a preview; the asset and both endpoints are grounded in this drawing',()=>{
  const text='把设备 E-102 名称改为塔顶全凝器，同时把图例换成卧式换热器';
  const p=plan(text);
  assert.deepEqual(p.questions,[]);
  assert.deepEqual(p.rows.map(x=>[x.op,x.id,x.after]),[
    ['rename','condenser-01','塔顶全凝器'],['symbol','condenser-01','卧式换热器']]);
  assert.equal(p.rows[1].symbol,'customer-horizontal');
  assert.throws(()=>legacy.proposeRename(text,model));
  assert.equal(model.units.find(x=>x.tag==='E-102').name,'塔顶冷凝器');
  assert.equal(plan('把 E-102 的图例换成卧式换热器',{},['rename']).rows[0].op,'symbol');
});
test('unknown trailing clauses, replies and negated requests cannot become names',()=>{
  const p=plan('把回流泵改名为新泵再帮我看下压力');
  assert.equal(p.rows[0].after,'新泵');
  assert.equal(p.questions.length,1);
  assert.equal(p.questions[0].clause,'帮我看下压力');
  assert.deepEqual(plan('不要把回流泵改名为新泵',{},['rename']).rows,[]);
  assert.equal(plan('把回流泵改名为“一级，备用”').rows[0].after,'一级，备用');
  assert.equal(planner.nameValue('“A”然后改名为“B”'),'');
  assert.equal(planner.nameValue('新泵，并把图例换成离心泵'),'');
  assert.equal(planner.splitInstructions('改名为“未完').unclosed,true);
});
test('ambiguous equipment and symbols ask a question while preserving earlier actions',()=>{
  const text='把泵改名为备用泵';
  assert.ok(plan(text).questions[0].options.length>1);
  assert.equal(plan(text,{0:{target:'P-102'}}).rows[0].id,'reflux-pump-01');
  const pending=plan('把 E-102 改名为全凝器，并把图例换成找不到的图例');
  assert.equal(pending.rows.length,1);
  assert.equal(pending.questions[0].field,'symbol');
  assert.equal(plan('把 E-999 的图例换成卧式换热器').questions[0].field,'target');
});
test('valve creation and binding resolve the pump discharge, not its suction or a guessed line',()=>{
  const text='在回流泵出口加一个调节阀，并把它绑定到回流管线';
  const p=plan(text);
  assert.deepEqual(p.rows.map(x=>x.op),['valve','bind']);
  assert.equal(p.rows[0].valveType,'调节阀');
  assert.equal(p.rows[1].stream,'reflux');
  assert.equal(p.rows[1].from,'reflux-pump-01');
  const conflict='在回流泵出口加阀，并绑定到 S-105';
  assert.equal(plan(conflict).questions[0].field,'stream');
  assert.deepEqual(plan(conflict).rows,[]);
  assert.equal(plan(conflict,{0:{stream:'S-106'}}).rows[1].stream,'reflux');
  assert.equal(plan('增加一个截止阀').questions[0].field,'stream');
  assert.equal(plan('增加一个截止阀',{0:{stream:'S-106'}}).rows[1].stream,'reflux');
  assert.equal(plan('在 S-999 上加阀').questions[0].field,'stream');
});
test('missing values and names next to a second instruction have explicit boundaries',()=>{
  assert.equal(plan('把 E-102 名称改为').questions[0].field,'name');
  assert.equal(plan('把 E-102 的名字换一下').questions[0].field,'name');
  const compressed=plan('把 E-102 改名为全凝器图例换成卧式换热器');
  assert.deepEqual(compressed.rows.map(x=>x.after),['全凝器','卧式换热器']);
  const twice=plan('把 E-102 改名为全凝器，再把全凝器改名为主冷凝器');
  assert.deepEqual(twice.rows.map(x=>[x.before,x.after]),[['塔顶冷凝器','全凝器'],['全凝器','主冷凝器']]);
  assert.equal(plan('给 E-102 注册邮箱',{},['symbol']).questions[0].field,'clause');
});
test('valve placement leaves room for its label, equipment, other valves and turns',()=>{
  const geometry={nodes:[{id:'tower',bbox:[-25,45,90,160]},{id:'pump',bbox:[540,-10,90,90]}],
    labels:[{bbox:[200,59,100,16]}],edges:[{id:'stream:reflux',points:[[550,30],[50,30],[50,80]]}]};
  const first=planner.valvePlacement(geometry,'reflux','调节阀',[]);
  assert.ok(first && first.distance<.82 && first.distance>.1);
  const second=planner.valvePlacement(geometry,'reflux','截止阀',first.boxes);
  assert.ok(second && Math.abs(first.distance-second.distance)>.08);
  const blocked={...geometry,nodes:[{bbox:[-100,-100,1000,1000]}]};
  assert.equal(planner.valvePlacement(blocked,'reflux','调节阀',[]),null);
  assert.equal(plan('在回流泵出口加调节阀',{},{0:'valve'},{...context,layout:null}).questions[0].field,'placement');
  const vertical={nodes:[],labels:[],edges:[{id:'stream:reflux',points:[[10,0],[10,400]]}]};
  assert.ok(planner.valvePlacement(vertical,'reflux','调节阀',[]).boxes[1][0]>10);
});
test('an ambiguous typed name or a selected stream cannot silently choose equipment',()=>{
  const pumps=model.units.map(x=>x.type==='pump'?{...x,name:'备用泵'}:x);
  const ctx={...context,model:{...model,units:pumps}};
  assert.equal(plan('把泵改名为备用一号',{0:{target:'备用泵'}},undefined,ctx).questions[0].field,'target');
  assert.equal(plan('把图例换成卧式换热器',{},undefined,{...context,selected:{kind:'stream',id:'reflux'}}).questions[0].field,'target');
});
