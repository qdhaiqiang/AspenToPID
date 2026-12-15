import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {createRequire} from 'node:module';
const {layoutBranchPid} = createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/branch-pid-diagram.js');
const fixture = JSON.parse(await readFile('fixtures/synthetic/fine-methanol-water.json','utf8'));
const kinds = ['distillation-column','heat-exchanger','pump','vessel','other'];
const symbols = kinds.map(kind=>({id:kind,kind,shape:'rect',color:'#ffffff'}));
const mapping = Object.fromEntries(kinds.map(kind=>[kind,kind]));
test('支路 P&ID 示意保持明确端点及候选状态，不改变输入',async()=>{
 const model=structuredClone(fixture); model.schema_version='0.3.0';
 model.junctions=[{id:'j1',name:'合成连接点',source:{origin:'unknown',source_reference:null},ports:[{id:'in',direction:'in'},{id:'out',direction:'out'}]}];
 const feed=model.streams.find(s=>s.id==='feed'), target=feed.to;
 feed.to={junction_id:'j1',port_id:'in'};
 model.streams.push({...structuredClone(feed),id:'branch-a',name:'合成物流',from:{junction_id:'j1',port_id:'out'},to:target});
 const pid={items:[{id:'valve-feed',kind:'valve',stream_id:'feed',status:'needs-review',tag:'V-1'},
                   {id:'rejected',kind:'instrument',stream_id:'feed',status:'rejected',tag:'I-1'}]};
 const original=structuredClone({model,pid});
 const graph=await layoutBranchPid(model,symbols,mapping,{'junction:j1':{x:100,y:200}}, {}, {},pid);
 assert.deepEqual({model,pid},original);
 assert.equal(graph.nodes.find(n=>n.id==='junction:j1').x,170);
 assert.ok(graph.nodes.find(n=>n.id==='pid:valve-feed').attrs.status.text.includes('待复核'));
 const valve=graph.nodes.find(n=>n.id==='pid:valve-feed'), junction=graph.nodes.find(n=>n.id==='junction:j1');
 const textBox={x:junction.x-70,y:junction.y-22,width:60,height:18};
 assert.ok(valve.x+valve.width+12<=textBox.x || textBox.x+textBox.width+12<=valve.x || valve.y+valve.height+12<=textBox.y || textBox.y+textBox.height+12<=valve.y);
 assert.ok(!graph.nodes.some(n=>n.id==='pid:rejected'));
 assert.deepEqual(graph.edges.find(e=>e.id==='stream:feed').target,{cell:'junction:j1',port:'junction-port:j1:in'});
 assert.ok(!graph.edges.some(e=>(e.source?.cell?.startsWith('pid:') || e.target?.cell?.startsWith('pid:')) && e.data?.entityKind!=='pid-lead'));
 assert.deepEqual(graph.edges.find(e=>e.id==='stream:branch-a').source,{cell:'junction:j1',port:'junction-port:j1:out'});
});

test('自动候选避开设备和已保留的人工位置；人工位置不被改动',async()=>{
 const model=structuredClone(fixture);model.schema_version='0.3.0';model.junctions=[];
 const pid={items:[
  {id:'auto-valve',kind:'valve',stream_id:'feed',status:'proposed'},
  {id:'auto-instrument',kind:'instrument',stream_id:'feed',status:'proposed'},
  {id:'fixed-valve',kind:'valve',stream_id:'cooled',status:'proposed',position:{x:10000,y:10000}}
 ]};
 const graph=await layoutBranchPid(model,symbols,mapping,{}, {}, {},pid);
 assert.deepEqual(graph.placementWarnings,[]);
 assert.deepEqual(((n)=>({x:n.x,y:n.y}))(graph.nodes.find(n=>n.id==='pid:fixed-valve')),pid.items[2].position);
 for(const id of ['pid:auto-valve','pid:auto-instrument']){
  const n=graph.nodes.find(node=>node.id===id);
  for(const other of graph.nodes.filter(node=>node!==n && node.data?.entityKind!=='pid-junction')){
   assert.ok(n.x+n.width+12<=other.x || other.x+other.width+12<=n.x || n.y+n.height+12<=other.y || other.y+other.height+12<=n.y,`${id} overlaps ${other.id}`);
  }
 }
});

test('有限搜索找不到空位时保留提示，不能静默宣称已避障',async()=>{
 const {layoutPid}=createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/pid_diagram.js');
 const base={nodes:[{id:'u1',x:0,y:0,width:20000,height:20000},{id:'u2',x:0,y:0,width:20000,height:20000}],
             edges:[{id:'stream:s',source:{cell:'u1'},target:{cell:'u2'},data:{entityId:'s'}}]};
 const graph=await layoutPid({},[],{}, {}, {},{items:[{id:'blocked',kind:'valve',stream_id:'s',status:'proposed'}]},base,{avoidCandidateBoxes:true});
 assert.deepEqual(graph.placementWarnings,['blocked']);assert.equal(graph.placementBudgetExceeded,false);
 const limited=await layoutPid({},[],{}, {}, {},{items:[{id:'limited',kind:'valve',stream_id:'s',status:'proposed'}]},base,{avoidCandidateBoxes:true,maxPlacementChecks:0});
 assert.deepEqual(limited.placementWarnings,['limited','pid:legend']);assert.equal(limited.placementBudgetExceeded,true);
});

test('候选位置取明确端口的中点，而不是高设备的中心',async()=>{
 const {layoutPid}=createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/pid_diagram.js');
 const base={nodes:[{id:'u1',x:0,y:200,width:100,height:400,ports:{items:[{id:'top',args:{x:50,y:0}}]}},
                    {id:'u2',x:0,y:0,width:100,height:100,ports:{items:[{id:'bottom',args:{x:50,y:100}}]}}],
             edges:[{id:'stream:s',source:{cell:'u1',port:'top'},target:{cell:'u2',port:'bottom'},data:{entityId:'s'}}]};
 const graph=await layoutPid({},[],{}, {}, {},{items:[{id:'v',kind:'valve',stream_id:'s',status:'proposed'}]},base,{usePortMidpoint:true});
 const valve=graph.nodes.find(n=>n.id==='pid:v');assert.deepEqual({x:valve.x,y:valve.y},{x:2,y:184});
});

test('支路图加宽后自动出口与分流点对齐，保留手动出口',async()=>{
 const model=structuredClone(fixture);
 model.schema_version='0.3.0';
 model.junctions=[{id:'split',name:'分流点',ports:[{id:'in',direction:'in'},
   {id:'out',direction:'out'},{id:'side',direction:'out'}]}];
 const feed=model.streams.find(s=>s.id==='feed'),target=feed.to;
 feed.to={junction_id:'split',port_id:'in'};
 model.streams.push({...feed,id:'through',from:{junction_id:'split',port_id:'out'},to:target},
                    {...feed,id:'side',from:{junction_id:'split',port_id:'side'},to:null});
 const position={'junction:split':{x:200,y:5000}};
 const draw=async p=>(await layoutBranchPid(model,symbols,mapping,p,{}, {},{items:[]})).nodes;
 const nodes=await draw(position);
 const mid=id=>{const n=nodes.find(n=>n.id===id);return n.x+n.width/2;};
 assert.ok(Math.abs(mid('junction:split')-mid('boundary:out:side'))<1e-6);
 const pinned=(await draw({...position,'boundary:out:side':{x:400,y:5375}})).find(n=>n.id==='boundary:out:side');
 assert.equal(pinned.x,680);
 assert.equal(pinned.y,5375);
});
