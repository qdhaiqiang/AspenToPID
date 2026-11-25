// Isolated synthetic routing experiment. Not a CAD baseline, an engineering drawing, or a security sandbox.
import {spawn,spawnSync} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
import probe from './poc-x6-route.cjs';
import diagram from '../src/cljs/aspen_to_pid/frontend/diagram.js';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190/').replace(/\/$/,'');
const dir=await mkdtemp(join(tmpdir(),'aspen-route-diff-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const until=Date.now()+timeout;let error;while(Date.now()<until){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('timeout')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;pending.set(n,{done,fail});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
const realSymbols=process.env.ASPEN_REAL_SYMBOLS==='1';
let base, regeneratedPortNode;
if(realSymbols){
 const model=JSON.parse(await readFile('fixtures/synthetic/continuous-methanol-water-demo.json','utf8'));
 const library=[{id:'ct',kind:'distillation-column',shape:'pfd-column-tall',color:'#ffffff'},
  {id:'hx',kind:'heat-exchanger',shape:'pfd-exchanger',color:'#ffffff'},
  {id:'pu',kind:'pump',shape:'pfd-pump',color:'#ffffff'},
  {id:'ve',kind:'vessel',shape:'pfd-vessel',color:'#ffffff'}];
 const mapping={'distillation-column':'ct','heat-exchanger':'hx',pump:'pu',vessel:'ve'};
 base=await diagram.layoutDiagram(model,library,mapping);
 const changed=structuredClone(model);changed.units.find(u=>u.id==='column-01').ports.find(p=>p.id==='feed').offset=0.35;
 regeneratedPortNode=(await diagram.layoutDiagram(changed,library,mapping)).nodes.find(n=>n.id==='unit:column-01');
 for(const node of base.nodes){
  if(node.data.entityKind==='unit'){
   assert.equal(node.ports.groups.engineering.attrs.circle.r,3);
   node.data.probeStyle={shape:'circle',radius:3,strokeOffset:0};
  }else{
   assert.equal(node.shape,'rect');
   assert.equal(node.attrs.body.strokeWidth,undefined);
   node.data.probeStyle={shape:'rect',strokeOffset:1};
  }
 }
}else base=JSON.parse(await readFile('test-js/fixtures/synthetic-x6-route-graph.json','utf8'));
const scenarios=[['baseline',g=>{}],['manual-two-bends',g=>{g.edges.find(e=>e.id==='stream:feed').vertices=[{x:380,y:530},{x:430,y:550}]}],
 ['move-obstacle',g=>{const n=g.nodes.find(n=>n.id==='unit:reflux-drum-01');n.x+=75;n.y+=45}],
 ['move-boundary',g=>{const n=g.nodes.find(n=>n.id==='boundary:out:bottoms');n.x-=120;n.y+=80}],
 ['port-with-stale-lead',g=>{const n=g.nodes.find(n=>n.id==='unit:column-01');n.data.portPositions.find(p=>p.id==='port:column-01:feed').y-=70}],
 ...(realSymbols?[['port-regenerated',g=>{const index=g.nodes.findIndex(n=>n.id==='unit:column-01');const old=g.nodes[index];g.nodes[index]={...regeneratedPortNode,x:old.x,y:old.y,data:{...regeneratedPortNode.data,probeStyle:old.data.probeStyle}}}]]:[]),
 ['crowded-obstacle',g=>{const n=g.nodes.find(n=>n.id==='unit:reflux-drum-01');n.x=370;n.y=500}],
 ['bend-inside-obstacle',g=>{g.edges.find(e=>e.id==='stream:feed').vertices=[{x:540,y:500}]}],
 ['combined-moves',g=>{const n=g.nodes.find(n=>n.id==='unit:reflux-drum-01');n.x-=140;n.y+=190;g.nodes.find(n=>n.id==='boundary:in:feed').y+=125;g.edges.find(e=>e.id==='stream:feed').vertices=[{x:320,y:730},{x:440,y:730}]}]];
if(realSymbols && process.env.ASPEN_CAD_REPLAY==='1'){
 const original=probe.probeCenterlines(base).find(e=>e.id==='stream:overhead');
 assert.ok(original && original.route.length>=3);
 if(process.env.ASPEN_CAD_REPLAY_ONLY==='1')scenarios.length=0;
 for(const [name,moveBoth] of [['cad-orthogonal-edit',true],['cad-diagonal-edit',false]]){
  const edited=spawnSync('.venv/bin/python',['scripts/route-replay-dxf-fixture.py'],{input:JSON.stringify({source:original.sourcePoint,vertices:original.route,target:original.targetPoint,orthogonal:moveBoth}),encoding:'utf8'});
  if(edited.status!==0)throw Error(`synthetic DXF fixture failed: ${edited.stderr}`);
  const points=JSON.parse(edited.stdout);assert.deepEqual(points[0],original.sourcePoint);assert.deepEqual(points.at(-1),original.targetPoint);
  const candidate=points.slice(1,-1);
  scenarios.push([name,g=>{g.edges.find(e=>e.id==='stream:overhead').vertices=structuredClone(candidate)}]);
 }
}
let child,browser;
try{
 child=spawn(chrome,['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
 const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
 browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json();const page=await cdp(target.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:1500,height:1100,deviceScaleFactor:1,mobile:false});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));
 await evaluate("document.body.innerHTML='<h2>合成路由对照，仅实验</h2><div id=canvas style=\"width:1400px;height:1000px;background:#fff\"></div>';document.body.style.background='#fff';document.body.style.color='#111';void 0");
 const x6=await readFile('node_modules/@antv/x6/dist/x6.min.js','utf8');await evaluate(`(0,eval)(${JSON.stringify(x6)});void 0`);
 const adaptive=await readFile('src/cljs/aspen_to_pid/frontend/adaptive-router.js','utf8');
 const reviewSource=await readFile('src/cljs/aspen_to_pid/frontend/pfd-review.js','utf8');
 const labelsSource=await readFile('src/cljs/aspen_to_pid/frontend/auto-labels.js','utf8');
 const results=[];
 for(const [name,modify] of scenarios){
  const graph=structuredClone(base);modify(graph);
  const observed=await evaluate(`(async()=>{const input=${JSON.stringify(graph)},mod={exports:{}};new Function('module','exports',${JSON.stringify(adaptive)})(mod,mod.exports);
    window.__graph?.dispose();const canvas=document.getElementById('canvas');canvas.replaceChildren();
    const nodes=input.nodes.map(n=>${realSymbols} ? ({...n,...(n.ports?{ports:{...n.ports,items:n.data.portPositions.map(p=>({id:p.id,group:'engineering',args:{x:p.x,y:p.y}}))}}:{})}) : ({...n,attrs:{body:{fill:'#fff',stroke:'#333',strokeWidth:2}},
     ...(n.data?.portPositions?{ports:{groups:{engineering:{position:'absolute',attrs:{circle:{r:3,magnet:false,stroke:'#456b8d',fill:'#fff'}}}},items:n.data.portPositions.map(p=>({id:p.id,group:'engineering',args:{x:p.x,y:p.y}}))}}:{})}));
    const drawing={nodes,edges:input.edges.map(e=>({...e,data:{entityKind:'stream',entityId:e.id.slice(7)}}))};window.__graph=new window.X6.Graph({container:canvas,grid:true});window.__graph.fromJSON(mod.exports.installAdaptiveFallback(drawing,window.X6.routerPresets));
    window.__graph.zoomToFit({padding:35,maxScale:1});
    if(${realSymbols}){const labelMod={exports:{}};new Function('module','exports',${JSON.stringify(labelsSource)})(labelMod,labelMod.exports);labelMod.exports.mountAutoPlace(window.__graph,canvas,()=>({}),()=>{}).schedule()}
    await new Promise(r=>setTimeout(r,${realSymbols?1800:600}));return window.__graph.getEdges().map(e=>{const v=window.__graph.findViewByCell(e);return {id:e.id,sourcePoint:v.sourcePoint,route:v.routePoints,targetPoint:v.targetPoint}})})()`);
  const expected=JSON.parse(JSON.stringify(probe.probeCenterlines(graph)));
  const delta=(a,b)=>Math.max(Math.abs(a.x-b.x),Math.abs(a.y-b.y)), finite=p=>p&&Number.isFinite(p.x)&&Number.isFinite(p.y);let max=0,diffs=[];
  if(observed.length!==expected.length||new Set(observed.map(x=>x.id)).size!==observed.length)
   diffs.push({error:'observed edge count or identity mismatch',expectedCount:expected.length,observedCount:observed.length});
  for(const e of expected){const a=observed.find(x=>x.id===e.id);if(!a||!Array.isArray(a.route)||a.route.length!==e.route.length||
      ![e.sourcePoint,e.targetPoint,...e.route,a.sourcePoint,a.targetPoint,...(a.route||[])].every(finite)){
    diffs.push({id:e.id,error:'missing, invalid or different point count',expected:e,actual:a});continue}
   const d=Math.max(delta(e.sourcePoint,a.sourcePoint),delta(e.targetPoint,a.targetPoint),...e.route.map((p,i)=>delta(p,a.route[i])),0);max=Math.max(max,d);if(d>1e-6)diffs.push({id:e.id,delta:d,expected:e,actual:a});}
  let cadReplay;
  if(name.startsWith('cad-')){
   const input=graph.edges.find(e=>e.id==='stream:overhead').vertices,actual=observed.find(e=>e.id==='stream:overhead').route;
   cadReplay={controlVertices:input,browserRoute:actual,unchanged:JSON.stringify(input)===JSON.stringify(actual)};
   assert.equal(cadReplay.unchanged,name==='cad-orthogonal-edit',`unexpected replay behavior: ${name}`);
  }
  const review=await evaluate(`(async()=>{const mod={exports:{}};new Function('module','exports',${JSON.stringify(reviewSource)})(mod,mod.exports);const spec=mod.exports.capture(window.__graph,document.getElementById('canvas'));const r=await fetch('/api/pfd/layout-review',{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify(spec)});if(!r.ok)throw Error('layout review failed');const data=await r.json();const local=mod.exports.portLeadFindings(window.__graph);return {status:data.status,errors:data.findings.filter(x=>x.severity==='ERROR').length,warnings:data.findings.filter(x=>x.severity==='WARN').length,localPortLeadFindings:local}})()`);
  const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile(`/tmp/aspen-route-diff-${realSymbols?'symbol-':''}${name}.png`,Buffer.from(screenshot.data,'base64'));
  if(realSymbols && name==='port-with-stale-lead'){
   assert.deepEqual(review.localPortLeadFindings.map(f=>f.objects[0]),['unit:column-01']);
   const ui=await evaluate(`(async()=>{const mod={exports:{}};new Function('module','exports',${JSON.stringify(reviewSource)})(mod,mod.exports);mod.exports.mountReview(window.__graph,document.getElementById('canvas'),document.body);const panel=document.querySelector('.pfd-review');panel.querySelector('button').click();for(let i=0;i<100;i++){await new Promise(r=>setTimeout(r,100));if(panel.textContent.includes('设备端口与图例引线不一致')){const before=panel.textContent;const n=window.__graph.getCellById('unit:column-01');n.setData({...n.getData(),__testRevision:1});await new Promise(r=>setTimeout(r,100));return {before,after:panel.textContent}}}throw Error('port lead issue not shown in review panel: '+panel.textContent)})()`);
   assert.match(ui.before,/设备端口与图例引线不一致/);assert.match(ui.after,/画布已变更，请重新检查/);
  }else assert.deepEqual(review.localPortLeadFindings,[]);
  results.push({scenario:name,maxDelta:max,differences:diffs,...(cadReplay?{cadReplay}:{}),review,screenshot:`/tmp/aspen-route-diff-${realSymbols?'symbol-':''}${name}.png`});
 }
 console.log(JSON.stringify({status:'EXPERIMENT',realSymbols,results,note:'Synthetic only; does not support untrusted input, production DXF, historical reproducibility, or engineering approval.'}));
 assert.ok(results.every(r=>r.differences.length===0),'routing experiment diverged; inspect output');
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
