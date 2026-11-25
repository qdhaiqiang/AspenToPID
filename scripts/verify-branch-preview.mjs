// Isolated synthetic candidate rendering; not part of the production editor or an engineering drawing.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190/').replace(/\/$/,'');
const dir=await mkdtemp(join(tmpdir(),'aspen-branch-preview-')), sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const until=Date.now()+timeout;let error;while(Date.now()<until){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('timeout')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;pending.set(n,{done,fail});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
const files=['pfd-symbols.js','pfd-port-geometry-v1.js','pfd-symbol-renderer-v1.js','boundary-orientation.js','diagram.js','branch-diagram.js','adaptive-router.js','auto-labels.js','pfd-review.js'];
const modules=Object.fromEntries(await Promise.all(files.map(async file=>[`./${file}`,await readFile(`src/cljs/aspen_to_pid/frontend/${file}`,'utf8')])));
const model=JSON.parse(await readFile('fixtures/synthetic/fine-methanol-water.json','utf8'));model.schema_version='0.3.0';
model.junctions=[{id:'j1',name:'合成支路',source:{origin:'unknown',source_reference:null},ports:[{id:'in',direction:'in'},{id:'out-a',direction:'out'},{id:'out-b',direction:'out'}]}];
const source=structuredClone(model.streams[0]),target=source.to;model.streams[0].to={junction_id:'j1',port_id:'in'};
model.streams.push({...source,id:'branch-a',name:'支路 A',from:{junction_id:'j1',port_id:'out-a'},to:target});
model.streams.push({...source,id:'branch-b',name:'支路 B',from:{junction_id:'j1',port_id:'out-b'},to:null,mass_flow_kg_h:null,mass_fractions:null});
const symbols=[['t','distillation-column'],['h','heat-exchanger'],['p','pump'],['v','vessel'],['o','other']].map(([id,kind])=>({id,kind,name:id,shape:'rect',color:'#ffffff',source:'合成'}));
const mapping=Object.fromEntries(symbols.map(x=>[x.kind,x.id]));
let child,browser;
try{
 child=spawn(chrome,['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
 const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
 browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const targetPage=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json();const page=await cdp(targetPage.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:1500,height:900,deviceScaleFactor:1,mobile:false});
 async function evalPage(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 await waitFor(()=>evalPage("!!document.querySelector('.titlebar-document')"));
 await evalPage(`document.body.innerHTML='<h2>合成支路原型 · 非工程图</h2><div id="candidate-canvas" style="width:1480px;height:820px;border:1px solid #bbb"></div>';void 0`);
 for(const file of ['node_modules/@antv/x6/dist/x6.min.js','node_modules/elkjs/lib/elk.bundled.js']){
   const src=await readFile(file,'utf8');await evalPage(`(0,eval)(${JSON.stringify(src)});void 0`);
 }
 const output=await evalPage(`(async()=>{const sources=${JSON.stringify(modules)},cache={};function req(name){if(name==='elkjs/lib/elk.bundled.js')return window.ELK;if(cache[name])return cache[name].exports;const m={exports:{}};cache[name]=m;new Function('module','exports','require',sources[name])(m,m.exports,req);return m.exports}
 const {layoutBranchPreview}=req('./branch-diagram.js'),adaptive=req('./adaptive-router.js'),labels=req('./auto-labels.js');window.__review=req('./pfd-review.js');
 const drawing=await layoutBranchPreview(${JSON.stringify(model)},${JSON.stringify(symbols)},${JSON.stringify(mapping)});
 const container=document.getElementById('candidate-canvas');window.__graph=new window.X6.Graph({container,background:{color:'#fbfdff'},grid:true});
 window.__graph.fromJSON(adaptive.installAdaptiveFallback(drawing,window.X6.routerPresets));window.__graph.zoomToFit({padding:45,maxScale:1.2});
 labels.mountAutoPlace(window.__graph,container,()=>({}),()=>{}).schedule();
 await new Promise(r=>setTimeout(r,1800));const j=window.__graph.getCellById('junction:j1');return {junction:!!j,edges:window.__graph.getEdges().map(e=>({id:e.id,from:e.getSource(),to:e.getTarget()}))}})()`);
 assert.ok(output.junction);
 assert.equal(output.edges.find(e=>e.id==='stream:feed').to.cell,'junction:j1');
 assert.equal(output.edges.find(e=>e.id==='stream:branch-a').from.cell,'junction:j1');
 assert.equal(output.edges.find(e=>e.id==='stream:branch-b').from.cell,'junction:j1');
 const review=await evalPage(`(async()=>{const spec=window.__review.capture(window.__graph,document.getElementById('candidate-canvas'));const response=await fetch('/api/pfd/layout-review',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(spec)});const result=await response.json();if(!response.ok)throw Error(JSON.stringify(result));return {status:result.status,findings:result.findings.map(x=>({code:x.code,severity:x.severity,objects:x.objects}))}})()`);
 const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-branch-preview.png',Buffer.from(screenshot.data,'base64'));
 const injected=await evalPage(`(async()=>{const j=window.__graph.getCellById('junction:j1'),p=j.getPosition(),size=j.getSize();const x=p.x+size.width/2,y=p.y+size.height/2;
 window.__graph.addEdge({id:'stream:unrelated-test',source:{x,y:y-100},target:{x,y:y+100},data:{entityKind:'stream',entityId:'unrelated-test'},attrs:{line:{stroke:'#ff0000'}}});
 await new Promise(r=>setTimeout(r,350));const spec=window.__review.capture(window.__graph,document.getElementById('candidate-canvas'));
 const response=await fetch('/api/pfd/layout-review',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(spec)});return response.json()})()`);
 assert.ok(injected.findings.some(f=>f.code==='JUNCTION_UNRELATED_CROSSING' && f.severity==='ERROR' && f.objects.includes('stream:unrelated-test')));
 console.log(JSON.stringify({status:'PASS rendered explicit endpoint identities and detected an unrelated crossing',review,screenshot:'/tmp/aspen-branch-preview.png',note:'synthetic draft only; geometrical checks do not verify process semantics or engineering approval'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
