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
 const result=await evalPage(`(async()=>{
  const graph=window.__graph, edge=graph.getCellById('stream:feed'), view=graph.findViewByCell(edge), points=[view.sourcePoint,...view.routePoints,view.targetPoint];
  const segments=points.slice(1).map((p,i)=>[points[i],p]).sort((a,b)=>Math.hypot(b[1].x-b[0].x,b[1].y-b[0].y)-Math.hypot(a[1].x-a[0].x,a[1].y-a[0].y));
  const [a,b]=segments[0],length=Math.hypot(b.x-a.x,b.y-a.y);if(length<10)throw Error('合成物流线段过短');
  const x=(a.x+b.x)/2,y=(a.y+b.y)/2,nx=-(b.y-a.y)/length,ny=(b.x-a.x)/length;
  graph.addEdge({id:'annotation:review-test',source:{x:x-30*nx,y:y-30*ny},target:{x:x+30*nx,y:y+30*ny},data:{entityKind:'annotation',entityId:'review-test',name:'合成自由线条'},attrs:{line:{stroke:'#cc3311'}},labels:[{attrs:{label:{text:'自由线条自身说明',fontSize:12}}}]});
  await new Promise(r=>setTimeout(r,700));const container=document.getElementById('candidate-canvas');
  const ownText=container.querySelector('[data-cell-id="annotation:review-test"] .x6-edge-label text');if(!ownText)throw Error('未渲染自身说明');
  const box=ownText.getBoundingClientRect(),center=graph.clientToLocal(box.x+box.width/2,box.y+box.height/2);
  graph.addEdge({id:'annotation:other',source:{x:center.x-40,y:center.y},target:{x:center.x+40,y:center.y},data:{entityKind:'annotation',entityId:'other',name:'另一自由线条'},attrs:{line:{stroke:'#3366cc'}}});
  graph.addEdge({id:'annotation:self',source:{x:30,y:30},vertices:[{x:90,y:90},{x:30,y:90}],target:{x:90,y:30},data:{entityKind:'annotation',entityId:'self',name:'自交线条'},attrs:{line:{stroke:'#663399'}}});
  await new Promise(r=>setTimeout(r,700));
  window.__disposeReview=window.__review.mountReview(graph,container,container.parentElement);
  const spec=window.__review.capture(graph,container),response=await fetch('/api/pfd/layout-review',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(spec)});
  if(!response.ok)throw Error('布局接口失败');return {spec,report:await response.json()}})()`);
 assert.equal(result.spec.annotations.length,3);assert.equal(result.spec.annotations[0].id,'annotation:review-test');
 assert.ok(!result.spec.edges.some(e=>e.id==='annotation:review-test'));
 assert.ok(result.report.findings.some(f=>f.code==='ANNOTATION_PIPE_CONTACT'&&f.severity==='WARN'&&f.objects.includes('stream:feed')&&f.objects.includes('annotation:review-test')));
 const ownLabelIndex=result.spec.labels.findIndex(l=>l.text==='自由线条自身说明');assert.ok(ownLabelIndex>=0);
 assert.equal(result.spec.labels[ownLabelIndex].annotation_owner,'annotation:review-test');
 assert.ok(result.report.findings.some(f=>f.code==='ANNOTATION_ANNOTATION_CONTACT'&&f.objects.includes('annotation:review-test')&&f.objects.includes('annotation:other')));
 assert.ok(result.report.findings.some(f=>f.code==='ANNOTATION_SELF_CONTACT'&&f.objects.includes('annotation:self')));
 assert.ok(result.report.findings.some(f=>f.code==='ANNOTATION_LABEL_CONTACT'&&f.objects.includes('annotation:other')&&f.objects.includes(`label${ownLabelIndex}`)));
 assert.ok(!result.report.findings.some(f=>f.code==='ANNOTATION_LABEL_CONTACT'&&f.objects.includes('annotation:review-test')&&f.objects.includes(`label${ownLabelIndex}`)));
 await evalPage("document.querySelector('.pfd-review button').click()");await waitFor(()=>evalPage("[...document.querySelectorAll('.pfd-review button')].some(b=>b.textContent.includes('自由线条与物流接触'))"));
 await evalPage("[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent.includes('自由线条与物流接触')).click()");
 assert.ok(await evalPage("!!document.querySelector('[data-cell-id=\"annotation:review-test\"].layout-review-highlight') && !!document.querySelector('[data-cell-id=\"stream:feed\"].layout-review-highlight')"));
 await evalPage("[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent.includes('自由线条相互接触')).click()");
 assert.ok(await evalPage("!!document.querySelector('[data-cell-id=\"annotation:review-test\"].layout-review-highlight') && !!document.querySelector('[data-cell-id=\"annotation:other\"].layout-review-highlight')"));
 await evalPage("[...document.querySelectorAll('.pfd-review li')].find(li=>li.innerText.includes('自由线条进入文字包围框')&&li.innerText.includes('自由线条自身说明')&&li.innerText.includes('[other]')).querySelector('button').click()");
 assert.ok(await evalPage("!!document.querySelector('[data-cell-id=\"annotation:other\"].layout-review-highlight') && !!document.querySelector('[data-cell-id=\"annotation:review-test\"] .x6-edge-label.layout-review-highlight')"));
 await evalPage("[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent.includes('自由线条自身接触')).click()");
 assert.ok(await evalPage("!!document.querySelector('[data-cell-id=\"annotation:self\"].layout-review-highlight')"));
 const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-free-line-review.png',Buffer.from(screenshot.data,'base64'));
 await evalPage("window.__graph.getCellById('annotation:review-test').remove();void 0");
 assert.ok(await evalPage("[...document.querySelectorAll('.pfd-review [role=status]')].some(x=>x.textContent.includes('请重新检查'))"));
 console.log(JSON.stringify({status:'PASS',annotation:'separate from process edges',contact:'pipe, other annotation, self contact and other note located; own note excluded',afterRemoval:'stale',screenshot:'/tmp/aspen-free-line-review.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
