import {spawn} from 'node:child_process';
import {mkdtemp,readFile,rm,writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
// Read-only browser capture of an explicitly selected isolated test drawing.
const origin=process.env.ASPEN_TEST_URL?.replace(/\/$/,''), drawing=process.env.ASPEN_PID_TEST_DRAWING,
  version=process.env.ASPEN_PID_TEST_VERSION;
if(!origin || !drawing || !version || !['localhost','127.0.0.1'].includes(new URL(origin).hostname) || new URL(origin).port==='3188')
  throw Error('Set ASPEN_TEST_URL to an isolated local service and specify ASPEN_PID_TEST_DRAWING and ASPEN_PID_TEST_VERSION');
const response=await fetch(`${origin}/api/assets/drawing/${encodeURIComponent(drawing)}/versions/${encodeURIComponent(version)}`);
if(!response.ok) throw Error(`Cannot load test drawing: HTTP ${response.status}`);
const snapshot=(await response.json()).snapshot;
const base='src/cljs/aspen_to_pid/frontend/', modules={};
async function add(file){const key='./'+file;if(modules[key])return;let code=await readFile(base+file,'utf8');modules[key]=code;for(const m of code.matchAll(/require\(['"]\.\/([^'"]+)['"]\)/g))await add(m[1].endsWith('.js')?m[1]:m[1]+'.js')}
for(const f of ['pid_diagram.js','branch-pid-labels.js','pid-inline-controls.js','cad-route-capture.js','pfd-review.js'])await add(f);
if (process.env.ASPEN_PID_TEST_SPACING) {
  const spacing=Number(process.env.ASPEN_PID_TEST_SPACING);
  if (!Number.isFinite(spacing) || spacing < 0.5 || spacing > 3) throw Error('Invalid test spacing');
  modules['./pid_diagram.js']=modules['./pid_diagram.js'].replace('const HORIZONTAL_SPACING = 1.7;',`const HORIZONTAL_SPACING = ${spacing};`);
}
if (process.env.ASPEN_PID_TEST_OLD_LINE_GAP === '1')
  modules['./pid_diagram.js']=modules['./pid_diagram.js'].replace("lineHeight:'2em'","lineHeight:'1em'");
const dir=await mkdtemp(join(tmpdir(),'pid-label-export-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function wait(fn){for(let i=0;i<300;i++){try{const v=await fn();if(v)return v}catch{}await sleep(100)}throw Error('timeout')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;pending.set(n,{done,fail});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
let child,browser;
try{
 child=spawn('/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',['--headless=new','--no-first-run','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
 const port=await wait(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
 browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json(),page=await cdp(target.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:1500,height:1000,deviceScaleFactor:1,mobile:false});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 await wait(()=>evaluate('!!document.body'));await evaluate(`document.body.innerHTML='<div id="probe" style="width:1450px;height:920px"></div>';void 0`);
 for(const f of ['node_modules/@antv/x6/dist/x6.min.js','node_modules/elkjs/lib/elk.bundled.js'])await evaluate(`(0,eval)(${JSON.stringify(await readFile(f,'utf8'))});void 0`);
 const result=await evaluate(`(async()=>{const sources=${JSON.stringify(modules)},cache={};function req(name){if(name==='elkjs/lib/elk.bundled.js')return window.ELK;if(cache[name])return cache[name].exports;const m={exports:{}};cache[name]=m;new Function('module','exports','require',sources[name])(m,m.exports,req);return m.exports}
 const s=${JSON.stringify(snapshot)},el=document.getElementById('probe'),g=new window.X6.Graph({container:el,grid:true,background:{color:'#fbfdff'}}),sleep=ms=>new Promise(r=>setTimeout(r,ms));
 const d=await req('./pid_diagram.js').layoutPid(s.case,s.symbols,s.mapping,s.positions,s.pid_routes||s.routes,s.pid,null,{avoidCandidateBoxes:true,usePortMidpoint:true,inlineAnchors:true,labelOffsets:s.label_offsets||{},annotations:s.annotations||[]});
 g.fromJSON(d);let controller=req('./pid-inline-controls.js').install(g,s.pid.items);g.zoomToFit({padding:30,maxScale:1.5});await sleep(900);req('./branch-pid-labels.js').placeBranchPidLabels(g,el,s.label_offsets||{});await sleep(500);
 for(const id of s.case.drawing_rules?.pid_cad_route_streams||[]) {
   const edge=g.getCellById('stream:'+id), view=g.findViewByCell(edge), actual=view?.routePoints;
   const expected=s.pid_routes?.['stream:'+id];
   if(!Array.isArray(expected)||!Array.isArray(actual)||actual.length!==expected.length||
      expected.some((p,i)=>Math.abs(actual[i].x-p.x*req('./pid_diagram.js').pfdToPidScale)>.1||Math.abs(actual[i].y-p.y)>.1))
     throw Error('P&ID 重新渲染未保留 CAD 折点：'+id);
   const points=[view.sourcePoint,...actual,view.targetPoint];
   if(points.slice(1).some((p,i)=>Math.abs(p.x-points[i].x)>.1&&Math.abs(p.y-points[i].y)>.1))
     throw Error('P&ID 重连后出现非正交线段：'+id);
 }
 const manifest=req('./cad-route-capture.js').capturePid(g),spec=req('./pfd-review.js').capture(g,el,{kind:'pid'});
 for(const [id,labels] of Object.entries(manifest.labels||{})) {
   if(!id.startsWith('stream:'))continue;
   const texts=labels.filter(item=>item.kind==='text');
   const conditions=texts.findIndex(item=>/^[TPF]:/.test(item.text));
   if(conditions>0) {
     const title=texts[conditions-1], detail=texts[conditions];
     if(title.y+title.h>detail.y+.5 && ${JSON.stringify(process.env.ASPEN_PID_TEST_OLD_LINE_GAP !== '1')})throw Error('物流名称与工况行距不足：'+id);
   }
 }
 const response=await fetch('/api/pfd/layout-review',{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify(spec)});
 if(!response.ok)throw Error('Layout review failed: '+await response.text());return {manifest,spec,review:await response.json()}})()`);
 const {manifest,spec,review}=result;
 const utilityEdges=Object.keys(manifest.edges).filter(id=>id.startsWith('pid-util-pipe:'));
 if(utilityEdges.some(id=>!spec.edges.some(edge=>edge.id===id))) throw Error('布局检查遗漏公用工程管线');
 await writeFile('/tmp/aspen-pid-capture.json',JSON.stringify({snapshot,manifest}));
 await writeFile('/tmp/aspen-pid-review.json',JSON.stringify(review,null,2));
 await writeFile('/tmp/aspen-pid-review-spec.json',JSON.stringify(spec,null,2));
 await writeFile('/tmp/aspen-pid-capture.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
 if(!manifest.labels || !Object.values(manifest.labels).some(items=>items.some(item=>item.kind==='text'))) throw Error('No rendered labels captured');
 console.log(JSON.stringify({edges:Object.keys(manifest.edges).length,measured:Object.values(manifest.labels).reduce((a,v)=>a+v.length,0),
   reviewStatus:review.status,findings:review.findings.reduce((a,f)=>(a[f.severity]=(a[f.severity]||0)+1,a),{}),
   capture:'/tmp/aspen-pid-capture.json',screenshot:'/tmp/aspen-pid-capture.png'}));
}finally{if(browser&&child){browser.send('Browser.close').catch(()=>{});await sleep(500);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
