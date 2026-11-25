import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {createRequire} from 'node:module';
const {graphInput,layoutBranchPreview}=createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/branch-diagram.js');
const fixture=JSON.parse(await readFile('fixtures/synthetic/fine-methanol-water.json','utf8'));
const symbols=[['t','distillation-column'],['h','heat-exchanger'],['p','pump'],['v','vessel'],['o','other']].map(([id,kind])=>({id,kind,name:id,shape:'rect',color:'#ffffff',source:'合成'}));
const mapping=Object.fromEntries(symbols.map(s=>[s.kind,s.id]));
function branch(){
 const model=structuredClone(fixture); model.schema_version='0.3.0';
 model.junctions=[{id:'j1',name:'合成连接点',source:{origin:'unknown',source_reference:null},ports:[{id:'in',direction:'in'},{id:'out-a',direction:'out'},{id:'out-b',direction:'out'}]}];
 const first=model.streams[0],target=first.to;
 first.to={junction_id:'j1',port_id:'in'};
 model.streams.push({...structuredClone(first),id:'branch-a',name:'支路 A',from:{junction_id:'j1',port_id:'out-a'},to:target});
 model.streams.push({...structuredClone(first),id:'branch-b',name:'支路 B',from:{junction_id:'j1',port_id:'out-b'},to:null,mass_flow_kg_h:null,mass_fractions:null});
 return model;
}
test('预览只绘制明确的连接点和端口，不改动原模型',async()=>{
 const model=branch(),before=structuredClone(model),drawing=await layoutBranchPreview(model,symbols,mapping);
 assert.deepEqual(model,before);
 assert.equal(drawing.nodes.filter(n=>n.data.entityKind==='junction').length,1);
 const feed=drawing.edges.find(e=>e.id==='stream:feed'),a=drawing.edges.find(e=>e.id==='stream:branch-a'),b=drawing.edges.find(e=>e.id==='stream:branch-b');
 assert.deepEqual(feed.target,{cell:'junction:j1',port:'junction-port:j1:in'});
 assert.deepEqual(a.source,{cell:'junction:j1',port:'junction-port:j1:out-a'});
 assert.deepEqual(b.source,{cell:'junction:j1',port:'junction-port:j1:out-b'});
 assert.notEqual(a.source.port,b.source.port);
 assert.equal(b.target.cell,'boundary:out:branch-b');
});
test('端口占用、错误方向、混合端点与大小写歧义均不能生成预览',()=>{
 const base=branch();
 for(const change of [m=>m.streams.at(-1).from.port_id='out-a',m=>m.streams[0].to.port_id='out-a',
   m=>m.streams[0].to.unit_id='column-01',m=>m.junctions.push({...m.junctions[0],id:'J1'})]){
   const candidate=structuredClone(base);change(candidate);assert.throws(()=>graphInput(candidate));
 }
});
test('预览保留显式设备与边界坐标、未变更物流折点和标注位置',async()=>{
 const model=branch();
 const positions={'unit:column-01':{x:700,y:500},'boundary:out:branch-b':{x:140,y:750}};
 const routes={'stream:cooled':[{x:850,y:200},{x:900,y:250}]};
 const offsets={'stream:cooled':{distance:0.4,offset:35}};
 const drawing=await layoutBranchPreview(model,symbols,mapping,positions,routes,offsets);
 assert.deepEqual(((n)=>({x:n.x,y:n.y}))(drawing.nodes.find(n=>n.id==='unit:column-01')),positions['unit:column-01']);
 assert.deepEqual(((n)=>({x:n.x,y:n.y}))(drawing.nodes.find(n=>n.id==='boundary:out:branch-b')),positions['boundary:out:branch-b']);
 const edge=drawing.edges.find(e=>e.id==='stream:cooled');
 assert.deepEqual(edge.vertices,routes['stream:cooled']);
 assert.deepEqual(edge.labels[0].position,offsets['stream:cooled']);
});

test('连接点采用显式图面坐标，拒绝无效坐标且不改变连接',async()=>{
 const model=branch(),before=structuredClone(model), positions={j1:{x:625,y:395}};
 const drawing=await layoutBranchPreview(model,symbols,mapping,{}, {}, {}, positions);
 const node=drawing.nodes.find(n=>n.id==='junction:j1');
 assert.deepEqual({x:node.x,y:node.y},positions.j1);assert.deepEqual(model,before);
 assert.deepEqual(drawing.edges.find(e=>e.id==='stream:feed').target,{cell:'junction:j1',port:'junction-port:j1:in'});
 await assert.rejects(layoutBranchPreview(model,symbols,mapping,{}, {}, {}, {j1:{x:Infinity,y:0}}));
});
