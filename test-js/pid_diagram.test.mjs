import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { readFile } from 'node:fs/promises';
const require = createRequire(import.meta.url);
const { layoutPid, pidToPfdX } = require('../src/cljs/aspen_to_pid/frontend/pid_diagram.js');
const data = JSON.parse(await readFile(new URL('../fixtures/synthetic/fine-methanol-water.json', import.meta.url)));
const kinds = ['distillation-column', 'heat-exchanger', 'pump', 'vessel', 'other'];
const symbols = kinds.map(k => ({ id: k, kind: k, shape: 'rect', color: '#ffffff' }));
const mapping = Object.fromEntries(kinds.map(k => [k, k]));

test('P&ID 候选可移动并与物流关联，拒绝候选不再显示', async () => {
  const items = [
    { id: 'v-feed', kind: 'valve', stream_id: 'feed', status: 'proposed', tag: null, position: {x: 123, y: 88} },
    { id: 'i-feed', kind: 'instrument', stream_id: 'feed', status: 'confirmed', tag: 'PI-101', position: null },
    { id: 'v-reject', kind: 'valve', stream_id: 'feed', status: 'rejected', tag: null, position: null },
  ];
  const graph = await layoutPid(data, symbols, mapping, {}, {}, {items});
  const valve = graph.nodes.find(n => n.id === 'pid:v-feed');
  const instrument = graph.nodes.find(n => n.id === 'pid:i-feed');
  assert.deepEqual([valve.x, valve.y], [123, 88]);
  assert.equal(instrument.attrs.letters.text, 'PI');
  assert.equal(instrument.attrs.loop.text, '101');
  assert.ok(!graph.nodes.some(n => n.id === 'pid:v-reject'));
  assert.equal(graph.edges.filter(e => e.data.entityKind === 'stream' && e.data.entityId === 'feed').length, 1);
  assert.ok(!graph.edges.some(e => (e.source?.cell?.startsWith('pid:') || e.target?.cell?.startsWith('pid:')) && e.data?.entityKind !== 'pid-lead'));
  // 关联物流由候选引线声明（点线，非接管/信号），并记录在节点 data.streamId。
  for (const id of ['pid:v-feed', 'pid:i-feed']) {
    const lead = graph.edges.find(e => e.id === `pid-lead:${id.slice(4)}`);
    assert.equal(lead.data.streamId, 'feed');
    assert.equal(lead.target.cell, id);
    assert.equal(graph.nodes.find(n => n.id === id).data.streamId, 'feed');
  }
});

test('管线号字段录入后编号框显示实际值，未填项保持待定', async () => {
  const pid = {items: [], schema_version: '0.3.0', source_version: 1, signals: [],
    lines: [{stream_id: 'feed', fluid_code: 'ME', dn: '50', basis: '合成依据'}]};
  const model = structuredClone(data);
  model.streams.find(s => s.id === 'feed').tag = 'S-101';
  model.streams.find(s => s.id === 'cooled').tag = 'S-102';
  const before = structuredClone(pid);
  const graph = await layoutPid(model, symbols, mapping, {}, {}, pid);
  assert.deepEqual(pid, before);
  const badge = graph.edges.find(e => e.id === 'stream:feed').labels[1];
  assert.equal(badge.attrs.sub.text, 'ME · DN50 · 等级待定 · 隔热待定');
  const other = graph.edges.find(e => e.id === 'stream:cooled');
  assert.equal(other.labels[1].attrs.sub.text, 'DN待定 · 等级待定');
});

test('公用工程候选绘为设备旁旗帜，点线仅声明关联，不改变输入', async () => {
  const pid = {items: [], schema_version: '0.4.0', source_version: 1, signals: [], lines: [],
    utilities: [{id: 'ut-1', fluid_code: 'CW', unit_id: 'exchanger-01', basis: '合成依据', position: null}]};
  const before = structuredClone(pid);
  const graph = await layoutPid(data, symbols, mapping, {}, {}, pid);
  assert.deepEqual(pid, before);
  const flag = graph.nodes.find(n => n.id === 'pid-util:ut-1');
  assert.equal(flag.attrs.code.text, 'CW');
  assert.equal(flag.attrs.status.text, '公用工程候选');
  assert.equal(flag.data.entityKind, 'pid-utility');
  const lead = graph.edges.find(e => e.id === 'pid-util-lead:ut-1');
  assert.equal(lead.data.entityKind, 'pid-lead');
  assert.equal(lead.target.cell, 'pid-util:ut-1');
  // 旗帜不压设备与其他节点（12px 间距）
  for (const other of graph.nodes.filter(n => n !== flag)) {
    assert.ok(flag.x+flag.width+12<=other.x || other.x+other.width+12<=flag.x ||
              flag.y+flag.height+12<=other.y || other.y+other.height+12<=flag.y, `flag overlaps ${other.id}`);
  }
  await assert.rejects(layoutPid(data, symbols, mapping, {}, {}, {...pid, utilities: [{...pid.utilities[0], unit_id: 'missing'}]}),
    /设备不存在/);
});

test('P&ID 设备显示间距可逆，坐标可同步回 PFD', async () => {
  const graph = await layoutPid(data, symbols, mapping, {'unit:column-01': {x: 100, y: 55}}, {}, {items: []});
  const node = graph.nodes.find(n => n.id === 'unit:column-01');
  assert.equal(node.x, 170);
  assert.equal(pidToPfdX(node.x), 100);
  assert.equal(node.y, 55);
});

test('P&ID 显示保留已保存的物流标注位置',async()=>{
  const manual={'stream:feed':{distance:0.3,offset:45}};
  const graph=await layoutPid(data,symbols,mapping,{}, {},{items:[]},null,{labelOffsets:manual});
  assert.deepEqual(graph.edges.find(e=>e.id==='stream:feed').labels[0].position,manual['stream:feed']);
});

test('只绘制用户明确填写的信号关系；撤回关系不绘制',async()=>{
 const items=[{id:'i-feed',kind:'instrument',stream_id:'feed',status:'proposed'},
              {id:'v-feed',kind:'valve',stream_id:'feed',status:'proposed'}];
 const signal={id:'s1',source_id:'i-feed',target_id:'v-feed',basis:'合成依据',state:'draft',withdrawal_basis:null};
 const model={items,signals:[signal]},before=structuredClone(model);
 const graph=await layoutPid(data,symbols,mapping,{}, {},model);
 assert.deepEqual(model,before);
 const edge=graph.edges.find(e=>e.id==='signal:s1');
 assert.deepEqual(edge.source,{cell:'pid:i-feed',magnet:'hit',anchor:{name:'bottom'},connectionPoint:{name:'anchor'}});
 assert.deepEqual(edge.target,{cell:'pid:v-feed',magnet:'hit',anchor:{name:'top'},connectionPoint:{name:'anchor'}});
 assert.equal(edge.data.entityKind,'pid-signal');assert.ok(edge.labels[0].attrs.label.text.includes('接点待定'));
 for (const [details, expected] of [
  [{signal_type:'4-20 mA',source_terminal:null,target_terminal:null,basis:'依据'},'接点待定'],
  [{signal_type:null,source_terminal:'AI-1',target_terminal:null,basis:'依据'},'接点未填全'],
  [{signal_type:null,source_terminal:null,target_terminal:'DO-1',basis:'依据'},'接点未填全'],
  [{signal_type:'4-20 mA',source_terminal:'AI-1',target_terminal:'DO-1',basis:'依据'},'接点待核对']]) {
  const draft={...signal,details}, original=structuredClone(draft);
  const rendered=await layoutPid(data,symbols,mapping,{}, {},{items,signals:[draft]});
  assert.equal(rendered.edges.find(e=>e.id==='signal:s1').labels[0].attrs.label.text,`信号草稿 · ${expected}`);
  assert.deepEqual(draft,original);
 }
 const withdrawn=await layoutPid(data,symbols,mapping,{}, {},{items,signals:[{...signal,state:'withdrawn',withdrawal_basis:'撤回'}]});
 assert.ok(!withdrawn.edges.some(e=>e.id==='signal:s1'));
 await assert.rejects(layoutPid(data,symbols,mapping,{}, {},{items,signals:[{...signal,target_id:'missing'}]}),/端点不存在/);
});


test('P&ID 横向展开时同步变换手工折点，且不修改输入或原图',async()=>{
  const routes={'stream:feed':[{x:100,y:20},{x:200,y:40}]}, before=structuredClone(routes);
  const graph=await layoutPid(data,symbols,mapping,{},routes,{items:[]});
  assert.deepEqual(graph.edges.find(e=>e.id==='stream:feed').vertices,[{x:170,y:20},{x:340,y:40}]);
  assert.deepEqual(routes,before);
  const override={nodes:[{id:'a',x:10,y:20,width:10,height:10},{id:'b',x:100,y:20,width:10,height:10}],
    edges:[{id:'stream:x',source:{cell:'a'},target:{cell:'b'},vertices:[{x:50,y:15}],data:{entityId:'x'}}]};
  const original=structuredClone(override),branch=await layoutPid(data,symbols,mapping,{}, {},{items:[]},override);
  assert.deepEqual(branch.edges[0].vertices,[{x:85,y:15}]);assert.deepEqual(override,original);
});
