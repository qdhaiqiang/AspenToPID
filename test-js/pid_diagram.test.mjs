import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { readFile } from 'node:fs/promises';
const require = createRequire(import.meta.url);
const { layoutPid, pidToPfdX } = require('../src/cljs/aspen_to_pid/frontend/pid_diagram.js');
const inline = require('../src/cljs/aspen_to_pid/frontend/pid-inline-controls.js');
const data = JSON.parse(await readFile(new URL('../fixtures/synthetic/fine-methanol-water.json', import.meta.url)));
const kinds = ['distillation-column', 'heat-exchanger', 'pump', 'vessel', 'other'];
const symbols = kinds.map(k => ({ id: k, kind: k, shape: 'rect', color: '#ffffff' }));
const mapping = Object.fromEntries(kinds.map(k => [k, k]));

test('设备液位测点引线连接设备轮廓并随设备移动，参考物流不是测点', async () => {
  const unit={id:'unit:drum',x:100,y:100,width:144,height:100,
    data:{entityKind:'unit',engineeringGeometry:{paths:[[[20,20],[120,20],[120,70],[20,70],[20,20]]]}},
    ports:{items:[]}};
  const out={id:'boundary:out:s',x:500,y:100,width:80,height:40,data:{entityKind:'boundary'},ports:{items:[]}};
  const base={nodes:[unit,out],edges:[{id:'stream:s',source:{cell:unit.id},target:{cell:out.id},data:{entityKind:'stream',entityId:'s'}}]};
  const item={id:'li',kind:'instrument',stream_id:'s',status:'proposed',position:null,
    equipment_anchor:{unit_id:'drum',side:'left',fraction:0.5,dx:-80,dy:-30}};
  const graph=await layoutPid({streams:[]},[],{}, {}, {},{items:[item]},base,{inlineAnchors:true});
  const node=graph.nodes.find(n=>n.id==='pid:li'),lead=graph.edges.find(e=>e.id==='pid-lead:li');
  assert.equal(node.data.equipmentAnchor,true);assert.equal(node.data.inlineAnchor,false);
  assert.deepEqual(lead.source,{x:190,y:145});
  assert.deepEqual({x:node.x+38,y:node.y+32},{x:110,y:115});
  assert.equal(lead.data.unitId,'drum');
  const moved={...base,nodes:[{...unit,x:200},out]};
  const next=await layoutPid({streams:[]},[],{}, {}, {},{items:[item]},moved,{inlineAnchors:true});
  assert.equal(next.edges.find(e=>e.id==='pid-lead:li').source.x,360);
});

test('有明确锚点的 P&ID 阀门直接落在管线上并按线路旋转，旧的固定位置保持不变', async () => {
  const items=[{id:'v',kind:'valve',stream_id:'feed',status:'proposed',position:null,pfd_anchor:{distance:.5,offset:0}},
    {id:'i',kind:'instrument',stream_id:'feed',status:'proposed',position:null,pfd_anchor:{distance:.25,offset:-30}},
    {id:'old',kind:'valve',stream_id:'feed',status:'proposed',position:{x:100,y:120},pfd_anchor:{distance:.5,offset:0}}];
  const graph=await layoutPid(data,symbols,mapping,{}, {},{items},null,{inlineAnchors:true});
  assert.equal(graph.nodes.find(n=>n.id==='pid:v').data.inlineAnchor,true);
  assert.equal(graph.nodes.find(n=>n.id==='pid:i').data.inlineAnchor,true);
  assert.ok(!graph.edges.some(e=>e.id==='pid-lead:v'));
  assert.ok(graph.edges.some(e=>e.id==='pid-lead:i'));
  assert.deepEqual([graph.nodes.find(n=>n.id==='pid:old').x,graph.nodes.find(n=>n.id==='pid:old').y],[100,120]);
  assert.ok(graph.edges.some(e=>e.id==='pid-lead:old'));
  assert.deepEqual(inline.positionFor(items[0],[{x:0,y:20},{x:100,y:20}]),{x:2,y:-30,base:{x:50,y:20},angle:0});
  assert.notEqual(inline.valvePath(items[0],0),inline.valvePath(items[0],90));
  assert.deepEqual(inline.positionFor(items[1],[{x:0,y:20},{x:100,y:20}]),{x:-13,y:-42,base:{x:25,y:20},angle:0});
});

test('P&ID 管线改道后绑定对象和仪表引线重新定位', () => {
  const previousRAF=globalThis.requestAnimationFrame, previousCancel=globalThis.cancelAnimationFrame;
  let nextFrame, token=0;
  globalThis.requestAnimationFrame=fn=>(nextFrame=fn,++token);
  globalThis.cancelAnimationFrame=()=>{};
  try {
    const handlers={},route={sourcePoint:{x:0,y:0},routePoints:[],targetPoint:{x:100,y:0}};
    const attrs={},valve={id:'pid:v',p:{x:0,y:0},getData:()=>({entityId:'v'}),getPosition(){return this.p;},
      getSize:()=>({width:96,height:92}),position(x,y){this.p={x,y};},attr(key,value){if(value!==undefined)attrs[key]=value;return attrs[key];}};
    const inst={id:'pid:i',p:{x:0,y:0},getData:()=>({entityId:'i'}),getPosition(){return this.p;},
      position(x,y){this.p={x,y};},attr() {}};
    const lead={source:{x:0,y:0},target:{cell:'pid:i'},getSource(){return this.source;},setSource(v){this.source=v;},
      getTarget(){return this.target;},setTarget(v){this.target=v;}};
    const signal={source:{cell:'pid:i'},target:{cell:'pid:v'},getData:()=>({entityKind:'pid-signal'}),
      getSource(){return this.source;},getTarget(){return this.target;},setSource(v){this.source=v;}};
    const stream={id:'stream:S'};
    const graph={getCellById:id=>({'pid:v':valve,'pid:i':inst,'pid-lead:i':lead,'stream:S':stream})[id],
      findViewByCell:()=>route,getNodes:()=>[],getEdges:()=>[signal],on:(e,f)=>handlers[e]=f,off:e=>delete handlers[e]};
    const items=[{id:'v',kind:'valve',stream_id:'S',status:'proposed',pfd_anchor:{distance:.5,offset:0}},
      {id:'i',kind:'instrument',stream_id:'S',status:'proposed',pfd_anchor:{distance:.2,offset:-30}}];
    let labelRefreshes=0;
    const controller=inline.install(graph,items,{onPositionChange:()=>labelRefreshes++});
    nextFrame();
    assert.deepEqual(lead.target.anchor,{name:'top',args:{dx:0,dy:58}});
    assert.equal(labelRefreshes,1);
    assert.deepEqual(valve.p,{x:2,y:-50});assert.deepEqual(lead.source,{x:20,y:0});
    assert.deepEqual(signal.source.anchor,{name:'right',args:{dx:-12,dy:-16}});
    route.targetPoint={x:0,y:200};handlers['edge:change:vertices']({});nextFrame();
    assert.equal(labelRefreshes,2);
    assert.deepEqual(valve.p,{x:-48,y:50});assert.deepEqual(lead.source,{x:0,y:40});
    assert.deepEqual(signal.source.anchor,{name:'top',args:{dy:58}});
    assert.equal(attrs['mask/height'],56);
    assert.deepEqual(inline.projectedAnchor(graph,items[0],valve),{distance:.5,offset:0});
    controller.dispose();
    assert.equal(Object.keys(handlers).length,0);
  } finally {globalThis.requestAnimationFrame=previousRAF;globalThis.cancelAnimationFrame=previousCancel;}
});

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
  assert.equal(badge.attrs.sub.text, 'ME · DN50');
  const other = graph.edges.find(e => e.id === 'stream:cooled');
  assert.equal(other.labels[1].attrs.sub, undefined);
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

test('公用工程供回管线有独立身份、方向与设备相对接点，设备移动时接点跟随', async () => {
  const unit={id:'unit:hx',x:100,y:100,width:144,height:100,
    data:{entityKind:'unit',engineeringGeometry:{paths:[[[20,20],[120,20],[120,80],[20,80],[20,20]]]}},ports:{items:[]}};
  const base={nodes:[unit],edges:[]};
  const utilities=[{id:'cws',fluid_code:'CWS',unit_id:'hx',basis:'典型候选，待核对',position:{x:500,y:200},
    direction:'supply',tap:{side:'right',fraction:.75}},
    {id:'cwr',fluid_code:'CWR',unit_id:'hx',basis:'典型候选，待核对',position:{x:500,y:100},
      direction:'return',tap:{side:'right',fraction:.25}}];
  const pid={items:[],utilities};
  const graph=await layoutPid({streams:[]},[],{}, {}, {},pid,base);
  const supply=graph.edges.find(e=>e.id==='pid-util-pipe:cws'),returned=graph.edges.find(e=>e.id==='pid-util-pipe:cwr');
  assert.equal(supply.data.entityKind,'pid-utility-pipe');
  assert.equal(supply.source.cell,'pid-util:cws');assert.equal(supply.target.cell,'unit:hx');
  assert.equal(returned.source.cell,'unit:hx');assert.equal(returned.target.cell,'pid-util:cwr');
  assert.ok(supply.target.anchor.args.dy > returned.source.anchor.args.dy);
  const moved=await layoutPid({streams:[]},[],{}, {}, {},pid,{...base,nodes:[{...unit,x:200}]});
  assert.deepEqual(moved.edges.find(e=>e.id===supply.id).target.anchor,supply.target.anchor);
  assert.deepEqual(graph.nodes.find(n=>n.id==='pid-util:cws').x,500);
  const unknown=await layoutPid({streams:[]},[],{}, {}, {},pid,{...base,nodes:[{...unit,data:{entityKind:'unit'}}]}, {avoidCandidateBoxes:true});
  assert.ok(!unknown.edges.some(e=>e.data.entityKind==='pid-utility-pipe'));
  assert.equal(unknown.nodes.find(n=>n.id==='pid-util:cws').attrs.status.text,'接管图例待核对');
  assert.ok(unknown.placementWarnings.some(w=>w.includes('图例轮廓不支持')));
});

test('公用工程阀门绑定到候选管线并形成可编辑控制信号', async () => {
  const model=JSON.parse(await readFile(new URL('../fixtures/synthetic/methanol-water-30-99-simulation.json', import.meta.url)));
  const candidate=require('../src/cljs/aspen_to_pid/frontend/continuous-candidate.js').candidateDefaults(model);
  const library=[['distillation-column','pfd-column-profile'],['heat-exchanger','pfd-exchanger-vertical'],
    ['pump','pfd-pump-generic'],['vessel','pfd-vessel-horizontal']]
    .map(([kind,shape])=>({id:kind,kind,shape,color:'#ffffff'}));
  const graph=await layoutPid(model,library,Object.fromEntries(library.map(s=>[s.kind,s.id])),{}, {},candidate.pid,null,{inlineAnchors:true});
  for(const id of ['cws-isolation-in','cws-control','cws-isolation-out','cwr-isolation',
                   'steam-isolation-in','steam-control','steam-isolation-out','condensate-isolation',
                   'condensate-trap','condensate-isolation-out']) {
    const node=graph.nodes.find(n=>n.id===`pid:${id}`);assert.ok(node,`缺少 ${id}`);assert.equal(node.data.inlineAnchor,true);
  }
  assert.equal(graph.nodes.find(n=>n.id==='pid:cws-control').data.streamId,'utility:candidate-cws');
  assert.equal(graph.edges.find(e=>e.id==='signal:overhead-pressure-control').target.cell,'pid:cws-control');
  assert.equal(graph.edges.find(e=>e.id==='signal:bottom-temperature-control').target.cell,'pid:steam-fic');
  assert.equal(graph.edges.find(e=>e.id==='signal:reboiler-steam-flow-control').target.cell,'pid:steam-control');
  const trap=graph.nodes.find(n=>n.id==='pid:condensate-trap');
  assert.equal(trap.data.customerVector.schema_version,'customer-vector-v1');
  assert.equal(trap.data.customerVector.elements.length,10);
  assert.equal(trap.attrs.glyph.d,'');
  for(const id of ['candidate-column-relief','candidate-drum-relief']) {
    const valve=graph.nodes.find(n=>n.id===`pid-relief:${id}`);
    assert.equal(valve.data.customerVector.schema_version,'customer-vector-v1');
    assert.equal(graph.edges.find(e=>e.id===`pid-relief-in:${id}`).target.cell,valve.id);
    assert.equal(graph.edges.find(e=>e.id===`pid-relief-out:${id}`).source.cell,valve.id);
    assert.equal(graph.nodes.find(n=>n.id===`pid-util:${id}`).attrs.code.text,'RL-01 密闭泄放界区');
  }
  const column=graph.nodes.find(n=>n.id==='unit:column-01');
  const inlet=graph.edges.find(e=>e.id==='pid-relief-in:candidate-column-relief');
  const contactY=column.y+column.height/2+inlet.source.anchor.args.dy;
  const ys=column.data.engineeringGeometry.paths.flat().map(p=>p[1]);
  assert.ok(contactY<=column.y+Math.min(...ys)+(Math.max(...ys)-Math.min(...ys))*.25);
  const legacy=structuredClone(candidate.pid);
  legacy.utilities.find(u=>u.id==='candidate-column-relief').tap.fraction=.2;
  delete legacy.utilities.find(u=>u.id==='candidate-drum-relief').destination;
  const guarded=await layoutPid(model,library,Object.fromEntries(library.map(s=>[s.kind,s.id])),{}, {},legacy,null,
    {inlineAnchors:true,avoidCandidateBoxes:true});
  assert.ok(!guarded.edges.some(e=>e.id==='pid-relief-in:candidate-column-relief'));
  assert.equal(guarded.nodes.find(n=>n.id==='pid-util:candidate-drum-relief').attrs.code.text,'泄放去向待定');
  assert.ok(guarded.placementWarnings.some(w=>w.includes('无法在设备指定方位可靠定位接管')));
});

test('泄放候选采用客户安全阀的底部入口、侧面出口并随保护设备移动', async () => {
  const relief=require('../src/cljs/aspen_to_pid/frontend/pid-relief.js');
  const unit={id:'unit:t',x:100,y:200,width:144,height:100,
    data:{entityKind:'unit',entityId:'t',engineeringGeometry:{paths:[[[20,20],[120,20],[120,80],[20,80],[20,20]]]}}};
  const util={id:'p',kind:'relief',unit_id:'t',valve_offset:{x:-130,y:-180},tap:{side:'top',fraction:.5}};
  const candidate=relief.layoutRelief(util,unit,(x,y)=>({x,y}));
  assert.equal(candidate.missingTap,false);
  assert.equal(candidate.edges[0].target.anchor.args.dx,-.75);
  assert.equal(candidate.edges[0].target.anchor.args.dy,28);
  assert.equal(candidate.edges[1].source.anchor.args.dx,-29.75);
  assert.equal(candidate.nodes[0].data.customerVector.elements.length,11);
  let handler,position={x:-30,y:20};
  const fitting={getData:()=>candidate.nodes[0].data,getPosition:()=>position,
    position:(x,y)=>{position={x,y}}};
  const graph={getNodes:()=>[fitting],on:(_name,f)=>{handler=f},off:()=>{handler=null}};
  const dispose=relief.install(graph);
  handler({node:{getData:()=>unit.data,getPosition:()=>({x:160,y:240})},options:{}});
  assert.deepEqual(position,{x:30,y:60});dispose();assert.equal(handler,null);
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
 assert.equal(typeof edge.router,'function');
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

test('P&ID 多行物流文字使用足够行距，保留原流程数据',async()=>{
  const original=structuredClone(data);
  const library=symbols.map(s=>s.kind==='distillation-column'?{...s,shape:'pfd-column'}:s);
  const graph=await layoutPid(data,library,mapping,{}, {},{items:[]});
  const text=graph.edges.find(e=>e.id==='stream:feed').labels[0].attrs.label;
  assert.ok(text.text.includes('\n'));
  assert.equal(text.lineHeight,'2em');
  assert.deepEqual(data,original);
});

test('CAD 回写的 P&ID 路线精确保留折点，普通手工路线继续自动避障',async()=>{
  const routes={'stream:feed':[{x:100,y:20},{x:200,y:20}]};
  const marked=structuredClone(data);
  marked.drawing_rules={...(marked.drawing_rules||{}),pid_cad_route_streams:['feed']};
  const exact=await layoutPid(marked,symbols,mapping,{},routes,{items:[]});
  const ordinary=await layoutPid(data,symbols,mapping,{},routes,{items:[]});
  assert.equal(exact.edges.find(e=>e.id==='stream:feed').router.name,'normal');
  assert.equal(ordinary.edges.find(e=>e.id==='stream:feed').router.name,'manhattan');
  assert.deepEqual(exact.edges.find(e=>e.id==='stream:feed').vertices,[{x:170,y:20},{x:340,y:20}]);
});

test('P&ID 放大界区文字后保留接图中心，分行文字与上下边线留隙', async () => {
  const model=structuredClone(data);
  const feed=model.streams.find(s=>!s.from);
  feed.boundary={material:'精馏塔上游来料混合液体物料',location:'预处理单元入口物料界区',area:'进料预处理装置界区内'};
  const {layoutDiagram}=require('../src/cljs/aspen_to_pid/frontend/diagram.js');
  const base=await layoutDiagram(model,symbols,mapping,{},{});
  const graph=await layoutPid(model,symbols,mapping,{},{},{items:[]},base);
  const id='boundary:in:'+feed.id;
  const before=base.nodes.find(n=>n.id===id), after=graph.nodes.find(n=>n.id===id);
  assert.equal(before.y,after.y);
  assert.equal(before.height,after.height);
  for(const [key,source] of [['destination','location'],['scope','area'],['material','material']]){
    const label=after.attrs[key], rows=label.text.split('\n');
    assert.equal(rows.join(''),feed.boundary[source]);
    assert.equal(label.fontSize,15);
    assert.ok(rows.every(line=>Array.from(line).length<=9));
    const half=rows.length*9;
    const {boundaryMid:mid,boundaryTop:top,boundaryLower:lower}=after.data;
    const [a,b]={material:[-Infinity,top],destination:[top,mid],scope:[mid,mid+lower]}[key];
    assert.ok(a<label.refY-half && label.refY+half<b);
  }
});
