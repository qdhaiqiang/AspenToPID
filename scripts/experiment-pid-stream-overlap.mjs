// Isolated, non-writing experiment for two explicitly supplied synthetic stream IDs.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,rm,writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
const origin=process.env.ASPEN_TEST_URL,drawing=process.env.ASPEN_PID_TEST_DRAWING,version=process.env.ASPEN_PID_TEST_VERSION;
const moving=process.env.ASPEN_PID_MOVING_STREAM,other=process.env.ASPEN_PID_OTHER_STREAM;
if(!origin||!drawing||!version||!moving||!other)throw Error('Set isolated ASPEN_TEST_URL, drawing/version and both synthetic stream IDs');
const response=await fetch(`${origin}/api/assets/drawing/${drawing}/versions/${version}`);if(!response.ok)throw Error(`HTTP ${response.status}`);
const snapshot=(await response.json()).snapshot;
const files=['pfd-symbols.js','pfd-port-geometry-v1.js','pfd-symbol-renderer-v1.js','boundary-orientation.js','diagram.js','pid_diagram.js','auto-labels.js','branch-pid-labels.js','pfd-review.js'];
const modules=Object.fromEntries(await Promise.all(files.map(async f=>[`./${f}`,await readFile(`src/cljs/aspen_to_pid/frontend/${f}`,'utf8')])));
const dir=await mkdtemp(join(tmpdir(),'aspen-pid-line-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,ms=30000){const end=Date.now()+ms;while(Date.now()<end){try{const v=await fn();if(v)return v}catch{}await sleep(100)}throw Error('timeout')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;pending.set(n,{done,fail});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
let child,browser;
try{
 child=spawn(process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
 const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json(),page=await cdp(target.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:1500,height:900,deviceScaleFactor:1,mobile:false});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 await waitFor(()=>evaluate('!!document.querySelector(".titlebar-document")'));
 await evaluate(`document.body.innerHTML='<h3>合成 P&ID 物流走线实验 · 不代表工程图</h3><div id="probe" style="width:1450px;height:820px"></div>';void 0`);
 for(const file of ['node_modules/@antv/x6/dist/x6.min.js','node_modules/elkjs/lib/elk.bundled.js']){const src=await readFile(file,'utf8');await evaluate(`(0,eval)(${JSON.stringify(src)});void 0`)}
 const results=await evaluate(`(async()=>{const sources=${JSON.stringify(modules)},cache={};function req(name){if(name==='elkjs/lib/elk.bundled.js')return window.ELK;if(cache[name])return cache[name].exports;const m={exports:{}};cache[name]=m;new Function('module','exports','require',sources[name])(m,m.exports,req);return m.exports}
 const {layoutPid}=req('./pid_diagram.js'),labels=req('./branch-pid-labels.js'),review=req('./pfd-review.js'),s=${JSON.stringify(snapshot)},el=document.getElementById('probe');
 const g=new window.X6.Graph({container:el,grid:true,background:{color:'#fbfdff'}}),d=await layoutPid(s.case,s.symbols,s.mapping,s.positions,s.routes,s.pid,null,{avoidCandidateBoxes:true,usePortMidpoint:true,labelOffsets:s.label_offsets||{}});
 const moving=${JSON.stringify('stream:'+moving)},other=${JSON.stringify('stream:'+other)}, wait=ms=>new Promise(r=>setTimeout(r,ms));
 const reset=async()=>{g.clearCells();g.fromJSON(d);g.zoomToFit({padding:40,maxScale:1});await wait(450);labels.placeBranchPidLabels(g,el,s.label_offsets||{});await wait(180)};
 const measure=async()=>{const spec=review.capture(g,el,{kind:'pid'}),r=await fetch('/api/pfd/layout-review',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(spec)}),v=await r.json();if(!r.ok)throw Error(JSON.stringify(v));return {errors:v.findings.filter(x=>x.severity==='ERROR').length,warnings:v.findings.filter(x=>x.severity==='WARN').length,overlap:v.findings.filter(x=>x.code==='LINE_OVERLAP'&&x.objects?.includes(moving)&&x.objects?.includes(other)).length}};
 await reset();let edge=g.getCellById(moving);if(!edge)throw Error('missing moving stream');if(Object.hasOwn(s.routes||{},moving))throw Error('fixture contains manual route');
 const terminals={source:edge.getSource(),target:edge.getTarget()},points=review.routeCenterline(g.findViewByCell(edge));if(!points||points.length<3)throw Error('missing routed centerline');
 const baseline=await measure(),otherPoints=review.routeCenterline(g.findViewByCell(g.getCellById(other))),overlaps=[];
 for(let i=1;i<points.length;i++)for(let j=1;j<otherPoints.length;j++){
  const [a,b,c,d]=[points[i-1],points[i],otherPoints[j-1],otherPoints[j]];
  const vertical=Math.abs(a[0]-b[0])<0.01&&Math.abs(c[0]-d[0])<0.01&&Math.abs(a[0]-c[0])<0.01;
  const horizontal=Math.abs(a[1]-b[1])<0.01&&Math.abs(c[1]-d[1])<0.01&&Math.abs(a[1]-c[1])<0.01;
  if(!vertical&&!horizontal)continue;
  const axis=vertical?1:0,lo=Math.max(Math.min(a[axis],b[axis]),Math.min(c[axis],d[axis])),hi=Math.min(Math.max(a[axis],b[axis]),Math.max(c[axis],d[axis]));
  if(hi-lo>1)overlaps.push({index:i,vertical,point:vertical?{x:a[0],y:(lo+hi)/2}:{x:(lo+hi)/2,y:a[1]}});
 }
 overlaps.sort((a,b)=>a.index-b.index);const trials=[],candidates=[];
 if(overlaps.length>=2)for(const first of [-120,-60,60,120])for(const second of [-120,-60,60,120]){
  const offset=(o,d)=>o.vertical?{x:o.point.x+d,y:o.point.y}:{x:o.point.x,y:o.point.y+d};candidates.push([offset(overlaps[0],first),offset(overlaps[1],second)]);
 }
 for(const vertices of candidates){await reset();edge=g.getCellById(moving);edge.setVertices(vertices);await wait(300);labels.placeBranchPidLabels(g,el,s.label_offsets||{});await wait(150);const outcome=await measure();trials.push({vertices,...outcome});if(JSON.stringify(terminals)!==JSON.stringify({source:edge.getSource(),target:edge.getTarget()}))throw Error('endpoints changed')}
 const best=trials.filter(t=>t.overlap===0&&t.errors<baseline.errors&&t.warnings<=baseline.warnings).sort((a,b)=>a.errors-b.errors||a.warnings-b.warnings)[0];
 await reset();if(best){g.getCellById(moving).setVertices(best.vertices);await wait(300);labels.placeBranchPidLabels(g,el,s.label_offsets||{});await wait(150)}g.zoomToFit({padding:40,maxScale:1});return {baseline,points,overlaps,trials,best:best||null,endpointsUnchanged:true}})()`);
 console.log(JSON.stringify(results));const shot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-pid-stream-overlap.png',Buffer.from(shot.data,'base64'));
 assert.ok(results.endpointsUnchanged);
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
