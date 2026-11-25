// Run against an isolated test server: ASPEN_TEST_URL=http://127.0.0.1:3301 node scripts/verify-continuous-candidate.mjs
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join,resolve} from 'node:path';
import assert from 'node:assert/strict';

const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3301').replace(/\/$/,'');
if(!process.env.ASPEN_TEST_URL || new URL(origin).port==='3188' || !['127.0.0.1','localhost'].includes(new URL(origin).hostname)) throw Error('必须明确指定隔离测试服务');
const dir=await mkdtemp(join(tmpdir(),'aspen-candidate-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=60000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('Timed out waiting for browser state')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;const timer=setTimeout(()=>{pending.delete(n);fail(Error(`CDP ${method} timed out`))},15000);pending.set(n,{done:value=>{clearTimeout(timer);done(value)},fail:error=>{clearTimeout(timer);fail(error)}});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);if(!p)return;pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
async function api(path){const r=await fetch(origin+path);if(!r.ok)throw Error(`HTTP ${r.status}: ${await r.text()}`);return r.json()}
let child,browser;
try{
  child=spawn(chrome,['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
  const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
  browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
  const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json(),page=await cdp(target.webSocketDebuggerUrl);
  await page.send('Emulation.setDeviceMetricsOverride',{width:1800,height:1150,deviceScaleFactor:1,mobile:false});
  async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
  const click=text=>evaluate(`[...document.querySelectorAll('button')].find(e=>e.textContent.trim()===${JSON.stringify(text)}&&!e.disabled)?.click()`);
  const drawn=()=>evaluate("document.querySelectorAll('[data-cell-id^=\"unit:\"]').length===7 && document.querySelectorAll('[data-cell-id^=\"stream:\"]').length===11 && document.querySelectorAll('[data-cell-id^=\"pfd-control:\"]').length===8");
  await waitFor(drawn,30000);await evaluate('window.confirm=()=>true');
  console.log('drawn:',JSON.stringify(await evaluate(`({controls:[...document.querySelectorAll('[data-cell-id^="pfd-control:"]')].map(x=>({id:x.dataset.cellId,text:x.textContent})),signals:document.querySelectorAll('[data-cell-id^="pfd-signal:"]').length,leads:document.querySelectorAll('[data-cell-id^="pfd-lead:"]').length})`)));
  await click('整页显示');await sleep(1000);
  await writeFile('/tmp/aspen-pfd-controls.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
  await click('展开布局检查');await waitFor(()=>evaluate("document.querySelector('.pfd-review .review-toggle')?.getAttribute('aria-expanded')==='true'"));
  await evaluate("(()=>{const f=window.fetch.bind(window);window.fetch=async(...a)=>{const r=await f(...a);if(String(a[0]).includes('/api/pfd/layout-review')){window.__review=await r.clone().json();window.__spec=JSON.parse(a[1].body)}return r}})()");
  await evaluate("document.querySelector('.pfd-review > button').click()");
  const review=await waitFor(()=>evaluate('window.__review'));
  const spec=await evaluate('window.__spec');
  await writeFile('/tmp/aspen-pfd-controls-review.json',JSON.stringify({review,spec},null,2));
  console.log('layout',JSON.stringify({status:review.status,counts:review.counts,controlChecks:review.metrics?.pfd_control_bindings_checked,codes:review.findings?.map(f=>f.code)}));
  assert.equal(review.metrics.pfd_control_bindings_checked,8);
  assert.equal(spec.control_leads.length,4);assert.equal(spec.control_signals.length,2);
  assert.ok(!review.findings.some(f=>['CONTROL_OFF_PIPE','CONTROL_LEAD_MISSING','CONTROL_LEAD_OFF_PIPE','CONTROL_SIGNAL_INVALID'].includes(f.code)),'对象绑定几何有错误');
  assert.equal(await evaluate("document.querySelectorAll('[data-cell-id^=\\\"pfd-signal:\\\"]').length"),2);
  await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
  const name=`管线对象隔离验证 ${Date.now()}`;
  const setInput=async(label,value)=>evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()===${JSON.stringify(label)}).querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(value)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
  await setInput('图纸名称',name);await click('保存图纸版本');
  const row=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
  const saved=await api(`/api/assets/drawing/${row.id}/versions/1`);
  assert.equal(saved.snapshot.pid.items.length,8);assert.equal(saved.snapshot.pid.signals.length,2);
  await click('流程图');await waitFor(drawn);await click('适应画布');await sleep(500);
  async function spot(id){return evaluate(`(()=>{const e=document.querySelector('[data-cell-id="'+${JSON.stringify(id)}+'"]');const r=(e.querySelector('rect[fill="transparent"]')||e).getBoundingClientRect();let grab=null;for(const [dx,dy] of [[.5,.5],[.5,.25],[.5,.75],[.25,.25],[.75,.25],[.25,.75],[.75,.75]]){const x=r.x+r.width*dx,y=r.y+r.height*dy;if(document.elementFromPoint(x,y)?.closest('[data-cell-id]')===e){grab={x,y};break}}return {x:r.x+r.width/2,y:r.y+r.height/2,width:r.width,height:r.height,hit:grab?e.dataset.cellId:null,grab}})()`)}
  async function drag(id,dx,dy){const p=await spot(id);console.log('drag',id,JSON.stringify(p));assert.equal(p.hit,id,`无法点击 ${id}`);const start=p.grab;await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',...start});await page.send('Input.dispatchMouseEvent',{type:'mousePressed',...start,button:'left',buttons:1,clickCount:1});for(let i=1;i<=10;i++)await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:start.x+dx*i/10,y:start.y+dy*i/10,button:'left',buttons:1});await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:start.x+dx,y:start.y+dy,button:'left',buttons:0,clickCount:1});await sleep(800)}
  const pipeHit=await evaluate(`(()=>{const e=document.querySelector('[data-cell-id="stream:FEED"]'),p=e.querySelector('path[pointer-events="none"]'),m=p.getScreenCTM(),len=p.getTotalLength();for(let i=2;i<48;i++){const q=p.getPointAtLength(len*i/50).matrixTransform(m);if(document.elementFromPoint(q.x,q.y)?.closest('[data-cell-id]')===e)return{x:q.x,y:q.y}}return null})()`);
  assert.ok(pipeHit,'无法选择进料管线');
  await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',...pipeHit});
  await page.send('Input.dispatchMouseEvent',{type:'mousePressed',...pipeHit,button:'left',buttons:1,clickCount:1});await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',...pipeHit,button:'left',buttons:0,clickCount:1});
  await waitFor(()=>evaluate("!!document.querySelector('.pfd-canvas-shell .x6-edge-tool-vertex-path')"),10000);
  const addPoint=await evaluate(`(()=>{const p=document.querySelector('.pfd-canvas-shell .x6-edge-tool-vertex-path'),m=p.getScreenCTM(),len=p.getTotalLength();for(let i=27;i<42;i++){const q=p.getPointAtLength(len*i/50).matrixTransform(m);if(document.elementFromPoint(q.x,q.y)===p)return{x:q.x,y:q.y}}return null})()`);
  assert.ok(addPoint,'无法添加管线折点');
  await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',...addPoint});
  await page.send('Input.dispatchMouseEvent',{type:'mousePressed',...addPoint,button:'left',buttons:1,clickCount:1});await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',...addPoint,button:'left',buttons:0,clickCount:1});
  await waitFor(()=>evaluate("!!document.querySelector('.pfd-canvas-shell .x6-edge-tool-vertex')"),10000);await sleep(300);
  const pipeBefore=await spot('pfd-control:feed-valve');
  const pathBefore=await evaluate("document.querySelector('[data-cell-id=\"stream:FEED\"] path[pointer-events=\"none\"]').getAttribute('d')");
  const signalBefore=await evaluate("document.querySelector('[data-cell-id=\"pfd-signal:feed-flow-control\"] path[pointer-events=\"none\"]').getAttribute('d')");
  const handle=await evaluate(`(()=>{const e=document.querySelector('.pfd-canvas-shell .x6-edge-tool-vertex'),r=e.getBoundingClientRect();return{x:r.x+r.width/2,y:r.y+r.height/2}})()`);
  await page.send('Input.dispatchMouseEvent',{type:'mousePressed',...handle,button:'left',buttons:1,clickCount:1});for(let i=1;i<=8;i++)await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:handle.x,y:handle.y-35*i/8,button:'left',buttons:1});await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:handle.x,y:handle.y-35,button:'left',buttons:0,clickCount:1});await sleep(800);
  const pipeAfter=await spot('pfd-control:feed-valve');
  const pathAfter=await evaluate("document.querySelector('[data-cell-id=\"stream:FEED\"] path[pointer-events=\"none\"]').getAttribute('d')");
  console.log('pipe drag geometry',JSON.stringify({pipeBefore,pipeAfter,pathBefore,pathAfter,handle}));
  assert.notEqual(pathBefore,pathAfter,'拖动折点没有改变管线');
  assert.ok(Math.hypot(pipeAfter.x-pipeBefore.x,pipeAfter.y-pipeBefore.y)>0.5,'调整管线折点后阀门未跟随');
  assert.notEqual(await evaluate("document.querySelector('[data-cell-id=\"pfd-signal:feed-flow-control\"] path[pointer-events=\"none\"]').getAttribute('d')"),signalBefore,'对象移动后控制信号线未跟随');
  const beforeValve=await spot('pfd-control:feed-valve');
  await drag('unit:T101CONT',70,-25);
  const afterValve=await spot('pfd-control:feed-valve');
  assert.ok(Math.hypot(afterValve.x-beforeValve.x,afterValve.y-beforeValve.y)>1,'设备/管线移动后阀门未跟随');
  await drag('pfd-control:feed-valve',30,0);
  await click('阀门与仪表');
  await waitFor(()=>evaluate("[...document.querySelectorAll('.pid-list-item')].some(e=>e.textContent.includes('进料流量控制'))"));
  await evaluate("[...document.querySelectorAll('.pid-list-item')].find(e=>e.textContent.includes('进料流量控制')).click()");
  await waitFor(()=>evaluate("[...document.querySelectorAll('label')].some(e=>e.textContent.trim()==='位号（可待定）')"));
  await setInput('位号（可待定）','FIC-TEST-001');
  await click('应用字段修改');await sleep(300);
  const originalTransform=await evaluate("document.querySelector('[data-cell-id=\"pfd-control:feed-fic\"]').getAttribute('transform')");
  const selectStream=async value=>evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.querySelector('span')?.textContent==='关联物流'&&x.querySelector('select')).querySelector('select');Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype,'value').set.call(e,${JSON.stringify(value)});e.dispatchEvent(new Event('change',{bubbles:true}))})()`);
  await selectStream('CAND-OVERHEAD');await click('应用字段修改');await sleep(500);
  assert.notEqual(await evaluate("document.querySelector('[data-cell-id=\"pfd-control:feed-fic\"]').getAttribute('transform')"),originalTransform,'更换关联物流后仪表未移动');
  await selectStream('FEED');await click('应用字段修改');await sleep(500);
  await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='编辑关系')"));
  await click('编辑关系');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='保存关系修改')"));
  await setInput('信号关系依据','隔离验证：进料流量候选控制关系，待工程确认');
  await click('保存关系修改');await sleep(500);
  await click('图纸版本');await click('保存图纸版本');
  await waitFor(async()=>(await api(`/api/assets/drawing/${row.id}`)).version===2);
  const changed=await api(`/api/assets/drawing/${row.id}/versions/2`);
  assert.ok(changed.snapshot.routes['stream:FEED']?.length,'管线折点没有保存');
  assert.notDeepEqual(changed.snapshot.pid.items.find(i=>i.id==='feed-valve').pfd_anchor,saved.snapshot.pid.items.find(i=>i.id==='feed-valve').pfd_anchor,'拖动阀门没有保存');
  assert.equal(changed.snapshot.pid.items.find(i=>i.id==='feed-fic').tag,'FIC-TEST-001','仪表字段没有保存');
  assert.equal(changed.snapshot.pid.signals.find(s=>s.id==='feed-flow-control').state,'withdrawn');
  assert.ok(changed.snapshot.pid.signals.some(s=>s.state==='draft'&&s.basis==='隔离验证：进料流量候选控制关系，待工程确认'));
  await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));
  await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
  await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);
  await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));
  await click('流程图');await waitFor(drawn);
  await click('图册与图签');await waitFor(()=>evaluate("document.querySelector('.book-graph')?.dataset.ready==='true'"));
  assert.equal(await evaluate("document.querySelectorAll('.book-graph [data-cell-id^=\"pfd-control:\"]').length"),8,'图册预览缺少管线对象');
  assert.equal(await evaluate("document.querySelectorAll('.book-graph [data-cell-id^=\"pfd-signal:\"]').length"),2,'图册预览缺少控制关系');
  console.log(JSON.stringify({status:'PASS',drawing:row.id,version:2,draggedPipe:true,movedValveWithPipe:true,draggedValve:true,editedSignal:true,reopened:true,bookPreview:true}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
