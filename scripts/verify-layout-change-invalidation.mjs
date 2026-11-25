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
 await evalPage(`(()=>{const container=document.getElementById('candidate-canvas');window.__disposeReview=window.__review.mountReview(window.__graph,container,container.parentElement);
 const original=window.fetch.bind(window);window.fetch=async(...args)=>{const response=await original(...args);if(args[0]==='/api/pfd/layout-review'&&!window.__held){window.__held=true;window.__heldReady=true;await new Promise(resolve=>window.__releaseReview=resolve)}return response};
 document.querySelector('.pfd-review button').click()})()`);
 await waitFor(()=>evalPage('window.__heldReady===true'));
 await evalPage("window.__graph.addNode({id:'unit:added-test',x:100,y:100,width:80,height:40,data:{entityKind:'unit',entityId:'added-test',unitType:'other',name:'测试设备'}});void 0");
 await evalPage('window.__releaseReview()');
 const status=await waitFor(()=>evalPage("[...document.querySelectorAll('.pfd-review [role=status]')].map(x=>x.textContent).find(x=>x.includes('检查完成')||x.includes('请重新检查')||x.includes('未完成布局检查'))"));
 assert.ok(status.includes('请重新检查'),status);
 async function rerun(){await sleep(500);await evalPage("document.querySelector('.pfd-review button').click()");const value=await waitFor(()=>evalPage("[...document.querySelectorAll('.pfd-review [role=status]')].map(x=>x.textContent).find(x=>x.includes('检查完成')||x.includes('未完成布局检查'))"),10000);assert.ok(value.includes('检查完成'),value)}
 await rerun();
 await evalPage("window.__graph.getCellById('unit:added-test').remove();void 0");
 assert.ok(await evalPage("[...document.querySelectorAll('.pfd-review [role=status]')].some(x=>x.textContent.includes('请重新检查'))"));
 await rerun();
 await evalPage("window.__graph.addEdge({id:'stream:added-test',source:{x:10,y:10},target:{x:100,y:10},data:{entityKind:'stream',entityId:'added-test'}});void 0");
 assert.ok(await evalPage("[...document.querySelectorAll('.pfd-review [role=status]')].some(x=>x.textContent.includes('请重新检查'))"));
 await rerun();
 await evalPage("window.__graph.getCellById('stream:added-test').remove();void 0");
 assert.ok(await evalPage("[...document.querySelectorAll('.pfd-review [role=status]')].some(x=>x.textContent.includes('请重新检查'))"));
 await rerun();
 await evalPage("window.__graph.translate(10,0);void 0");assert.ok(await evalPage("[...document.querySelectorAll('.pfd-review [role=status]')].some(x=>x.textContent.includes('检查完成'))"));
 await evalPage("window.__graph.getCellById('unit:column-01').hide();void 0");
 assert.ok(await evalPage("[...document.querySelectorAll('.pfd-review [role=status]')].some(x=>x.textContent.includes('请重新检查'))"));
 await evalPage("window.__graph.getCellById('unit:column-01').show();void 0");await rerun();
 await evalPage("window.__graph.getCellById('stream:feed').hide();void 0");
 assert.ok(await evalPage("[...document.querySelectorAll('.pfd-review [role=status]')].some(x=>x.textContent.includes('请重新检查'))"));
 assert.equal(await evalPage("document.querySelector('.pfd-review summary').textContent"),'检查结果');
 assert.equal(await evalPage("document.querySelectorAll('.pfd-review ol li').length"),0);
 await evalPage("document.querySelector('.pfd-review button').click()");
 const hiddenStatus=await waitFor(()=>evalPage("[...document.querySelectorAll('.pfd-review [role=status]')].map(x=>x.textContent).find(x=>x.includes('未完成布局检查')||x.includes('检查完成'))"),10000);
 assert.ok(hiddenStatus.includes('存在隐藏图元'),hiddenStatus);
 const hiddenShot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-layout-hidden.png',Buffer.from(hiddenShot.data,'base64'));
 await evalPage("window.__graph.getCellById('stream:feed').show();void 0");await rerun();
 for(const operation of [
  "window.__graph.getCellById('stream:feed').setRouter({name:'orth'});void 0",
  "window.__graph.getCellById('stream:feed').setConnector({name:'normal'});void 0",
  "window.__graph.getCellById('stream:feed').attr('line/targetMarker',null);void 0",
  "window.__graph.getCellById('stream:feed').setData({...window.__graph.getCellById('stream:feed').getData(),tag:'改动的物流标签'});void 0"
 ]){
  await evalPage(operation);
  assert.ok(await evalPage("[...document.querySelectorAll('.pfd-review [role=status]')].some(x=>x.textContent.includes('请重新检查'))"),operation);
  await rerun();
 }
 const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-layout-invalidation.png',Buffer.from(screenshot.data,'base64'));
 console.log(JSON.stringify({status:'PASS',inFlight:'added node invalidates',afterCheck:'node/edge/router/connector/attributes/data changes invalidate; hidden graph blocked; pan preserves',screenshot:'/tmp/aspen-layout-invalidation.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
