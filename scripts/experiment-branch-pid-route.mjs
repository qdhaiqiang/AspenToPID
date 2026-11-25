// Isolated candidate-routing experiment; never writes drawing versions.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,rm,writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
const origin=process.env.ASPEN_TEST_URL, drawing=process.env.ASPEN_PID_TEST_DRAWING, draft=process.env.ASPEN_PID_TEST_DRAFT;
if(!origin||!drawing||!draft)throw Error('Set ASPEN_TEST_URL, ASPEN_PID_TEST_DRAWING and ASPEN_PID_TEST_DRAFT for an isolated synthetic fixture');
const sheet=process.env.ASPEN_PID_TEST_SHEET||'synthetic-pid';
const response=await fetch(`${origin}/api/drawings/${drawing}/branch-drafts/${draft}/application-preview/pages/${sheet}`);
if(!response.ok)throw Error(`candidate HTTP ${response.status}`);const candidate=await response.json();assert.equal(candidate.kind,'pid');
const files=['pfd-symbols.js','pfd-port-geometry-v1.js','pfd-symbol-renderer-v1.js','boundary-orientation.js','diagram.js','branch-diagram.js','pid_diagram.js','branch-pid-diagram.js','auto-labels.js','branch-pid-labels.js','pfd-review.js'];
const modules=Object.fromEntries(await Promise.all(files.map(async f=>[`./${f}`,await readFile(`src/cljs/aspen_to_pid/frontend/${f}`,'utf8')])));
const dir=await mkdtemp(join(tmpdir(),'aspen-pid-route-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,ms=30000){const end=Date.now()+ms;while(Date.now()<end){try{const v=await fn();if(v)return v}catch{}await sleep(100)}throw Error('timeout')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;pending.set(n,{done,fail});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
let child,browser;
try{
 child=spawn(process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
 const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
 browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json(),page=await cdp(target.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:1500,height:900,deviceScaleFactor:1,mobile:false});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 await waitFor(()=>evaluate('!!document.querySelector(".titlebar-document")'));
 await evaluate(`document.body.innerHTML='<h3>合成 P&ID 路由实验 · 不代表工程图</h3><div id="probe" style="width:1450px;height:820px"></div>';void 0`);
 for(const file of ['node_modules/@antv/x6/dist/x6.min.js','node_modules/elkjs/lib/elk.bundled.js']){const src=await readFile(file,'utf8');await evaluate(`(0,eval)(${JSON.stringify(src)});void 0`)}
 const results=await evaluate(`(async()=>{const sources=${JSON.stringify(modules)},cache={};function req(name){if(name==='elkjs/lib/elk.bundled.js')return window.ELK;if(cache[name])return cache[name].exports;const m={exports:{}};cache[name]=m;new Function('module','exports','require',sources[name])(m,m.exports,req);return m.exports}
 const {layoutBranchPid}=req('./branch-pid-diagram.js'),labels=req('./branch-pid-labels.js'),review=req('./pfd-review.js'),s=${JSON.stringify(candidate.snapshot)},el=document.getElementById('probe');
 const g=new window.X6.Graph({container:el,grid:true,background:{color:'#fbfdff'}}),d=await layoutBranchPid(s.case,s.symbols,s.mapping,s.positions,s.routes,s.label_offsets||{},s.pid);
 g.fromJSON(d);g.zoomToFit({padding:40,maxScale:1});await new Promise(r=>setTimeout(r,800));labels.placeBranchPidLabels(g,el,s.label_offsets||{});await new Promise(r=>setTimeout(r,300));
 const edge=g.getCellById('pid-stream:overhead:b');if(!edge){g.zoomToFit({padding:40,maxScale:1});return {obsolete:true,reason:'当前候选图已移除未经确认的阀门接管及仪表控制连线；历史分段线路不再生成。'}}
 const endpoints={source:edge.getSource(),target:edge.getTarget()},target=g.getCellById(endpoints.target.cell).getBBox(),saved=edge.getVertices();
 const measure=async()=>{const spec=review.capture(g,el,{kind:'pid'}),r=await fetch('/api/pfd/layout-review',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(spec)}),v=await r.json();if(!r.ok)throw Error(JSON.stringify(v));return {errors:v.findings.filter(x=>x.severity==='ERROR').length,warnings:v.findings.filter(x=>x.severity==='WARN').length,overlap:v.findings.some(x=>x.code==='LINE_OVERLAP'&&x.objects?.includes('pid-stream:overhead:a')&&x.objects?.includes('pid-stream:overhead:b'))}};
 const baseline=await measure(), trials=[];const points=[{x:target.x-80,y:target.y-80},{x:target.x+target.width+80,y:target.y-80},{x:target.x-80,y:target.y+target.height+80},{x:target.x+target.width+80,y:target.y+target.height+80}];
 for(const point of points){edge.setVertices([point]);await new Promise(r=>setTimeout(r,180));const outcome=await measure();trials.push({point,...outcome});}
 const best=trials.filter(t=>!t.overlap&&t.errors<baseline.errors).sort((a,b)=>a.errors-b.errors||a.warnings-b.warnings)[0];edge.setVertices(best?[best.point]:saved);await new Promise(r=>setTimeout(r,150));if(JSON.stringify(endpoints)!==JSON.stringify({source:edge.getSource(),target:edge.getTarget()}))throw Error('端点发生变化');
 g.zoomToFit({padding:40,maxScale:1});window.__pidProbe=g;return {baseline,trials,best:best||null,endpointsUnchanged:true}})()`);
 console.log(JSON.stringify(results));const shot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-pid-route-experiment.png',Buffer.from(shot.data,'base64'));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
