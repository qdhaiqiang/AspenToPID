import test from 'node:test';
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
const {installAnnotationDrag}=createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/drawing-tools.js');

function fixture(){
 const listeners=new Map(),events=new Map(),commits=[];
 global.document={addEventListener:(n,f)=>listeners.set(n,f),removeEventListener:(n,f)=>{if(listeners.get(n)===f)listeners.delete(n)}};
 let unlocked=true,source={x:10,y:20},target={x:50,y:60},vertices=[{x:30,y:40}];
 const edge={getData:()=>({entityKind:'annotation',entityId:'mark-1'}),getSource:()=>source,getTarget:()=>target,getVertices:()=>vertices,
  setSource:p=>source=p,setTarget:p=>target=p,setVertices:p=>vertices=p};
 const graph={on:(n,f)=>events.set(n,f),off:(n,f)=>{if(events.get(n)===f)events.delete(n)},clientToLocal:(x,y)=>({x:x/2,y:y/2})};
 const dispose=installAnnotationDrag(graph,()=>unlocked,(...args)=>commits.push(args));
 const mouse=(x,y)=>({clientX:x,clientY:y,button:0});
 return {edge,commits,events,listeners,dispose,mouse,lock:()=>unlocked=false,points:()=>[source,...vertices,target]};
}
test('拖动保留折线形状，缩放转换后仅在释放时提交一次',()=>{
 const f=fixture();f.events.get('edge:mousedown')({e:f.mouse(100,100),edge:f.edge});
 f.listeners.get('mousemove')(f.mouse(140,120));assert.deepEqual(f.points(),[{x:30,y:30},{x:50,y:50},{x:70,y:70}]);
 assert.equal(f.commits.length,0);f.listeners.get('mouseup')(f.mouse(140,120));
 assert.deepEqual(f.commits,[['mark-1',[{x:10,y:20},{x:30,y:40},{x:50,y:60}],[{x:30,y:30},{x:50,y:50},{x:70,y:70}]]]);f.dispose();
});
test('Esc、锁定及超出坐标范围均恢复原线且不提交',()=>{
 for(const cause of ['escape','lock','outside']){
  const f=fixture();f.events.get('edge:mousedown')({e:f.mouse(100,100),edge:f.edge});f.listeners.get('mousemove')(f.mouse(140,120));
  if(cause==='escape')f.listeners.get('keydown')({key:'Escape',target:{tagName:'DIV'}});
  if(cause==='lock'){f.lock();f.listeners.get('mousemove')(f.mouse(150,130));}
  if(cause==='outside')f.listeners.get('mousemove')(f.mouse(3000000,100));
  assert.deepEqual(f.points(),[{x:10,y:20},{x:30,y:40},{x:50,y:60}]);assert.equal(f.commits.length,0);f.dispose();
 }
});
