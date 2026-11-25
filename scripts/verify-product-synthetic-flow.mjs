// Synthetic end-to-end check. No real Aspen/AutoCAD or engineering approval is implied.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {resolve,join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190').replace(/\/$/,'');
if(process.env.ASPEN_TEST_ALLOW_WRITES!=='1'||!process.env.ASPEN_TEST_URL||new URL(origin).port==='3188'||!['127.0.0.1','localhost'].includes(new URL(origin).hostname))throw Error('需显式指定允许创建测试图纸的本机隔离服务');
const dir=await mkdtemp(join(tmpdir(),'aspen-e2e-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('Timed out waiting for browser state')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;const timer=setTimeout(()=>{pending.delete(n);fail(Error(`CDP ${method} timed out`))},15000);pending.set(n,{done:value=>{clearTimeout(timer);done(value)},fail:error=>{clearTimeout(timer);fail(error)}});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);if(!p)return;pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
async function api(path,options){const r=await fetch(origin+path,options);if(!r.ok)throw Error(`HTTP ${r.status}: ${await r.text()}`);return r.json()}
const post=body=>({method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify(body)});
let child,browser;
try{
 child=spawn(chrome,['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
 const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
 browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json(),page=await cdp(target.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:1500,height:1050,deviceScaleFactor:1,mobile:false});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 const click=text=>evaluate(`[...document.querySelectorAll('button')].find(e=>e.textContent.trim()===${JSON.stringify(text)}&&!e.disabled)?.click()`);
 await waitFor(()=>evaluate("!!document.querySelector('input[type=file]')"));
 await evaluate("window.confirm=()=>true");console.log("e2e: importing synthetic JSON");
 const sourcePath=resolve('fixtures/synthetic/fine-methanol-water.json'),source=await readFile(sourcePath);
 const doc=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'input[type=file]'});
 await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[sourcePath]});
 await waitFor(()=>evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent.includes('首次保存会同时归档源文件'))"));
 console.log('e2e: source imported');await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 const name=`合成全流程 ${Date.now()}`;
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const drawing=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 console.log('e2e: first version saved');const v1=await api(`/api/assets/drawing/${drawing.id}/versions/1`),pageId=v1.snapshot.drawing_book.active_id;
 const sourceResponse=await fetch(`${origin}/api/drawings/${drawing.id}/versions/1/input-sources/${pageId}/file`);assert.equal(sourceResponse.status,200);assert.deepEqual(Buffer.from(await sourceResponse.arrayBuffer()),source);
 await click('P&ID 初稿');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='生成阀门与仪表候选'&&!b.disabled)"));
 await click('生成阀门与仪表候选');await waitFor(()=>evaluate("document.querySelectorAll('.pid-list-item').length>0"));
 await waitFor(()=>evaluate("!!document.querySelector('.pid-canvas-shell .pfd-review .review-toggle')"));
 const checkPidToolbar=async()=>{
   const state=await evaluate(`(()=>{const shell=document.querySelector('.pid-canvas-shell'),paper=shell.querySelector('.drawing-sheet'),bar=shell.querySelector('.drawing-toolbar');
     return {inside:paper.querySelectorAll('.drawing-toolbar,.pid-zoom-controls,.pfd-review,.layer-controls').length,
       bottom:bar.getBoundingClientRect().bottom,top:paper.getBoundingClientRect().top,
       reviewInToolbar:bar.contains(shell.querySelector('.pfd-review')),zoomInToolbar:bar.contains(shell.querySelector('[aria-label="放大 P&ID"]'))}})()`);
   assert.equal(state.inside,0,'P&ID 图纸内部仍有工作台控件');assert.ok(state.reviewInToolbar&&state.zoomInToolbar);assert.ok(state.bottom<=state.top+1,JSON.stringify(state));
 };
 await checkPidToolbar();
 await evaluate("document.querySelector('.pid-canvas-shell .pfd-review .review-toggle').click()");
 await waitFor(()=>evaluate("document.querySelector('.pid-canvas-shell .pfd-review .review-toggle').getAttribute('aria-expanded')==='true'"));await checkPidToolbar();
 await evaluate("document.querySelector('.pid-canvas-shell .pfd-review .review-toggle').click()");
 await waitFor(()=>evaluate("document.querySelector('.pid-canvas-shell .pfd-review .review-toggle').getAttribute('aria-expanded')==='false'"));
 const pidTransform=()=>evaluate("document.querySelector('.pid-canvas-shell .x6-graph-svg-viewport')?.getAttribute('transform')");
 const pidBefore=await pidTransform();await evaluate("document.querySelector('[aria-label=\"放大 P&ID\"]').click()");await waitFor(async()=>(await pidTransform())!==pidBefore);
 const savePid=()=>evaluate("[...document.querySelectorAll('.pid-panel button')].find(b=>b.textContent.trim()==='保存图纸版本').click()");
 await savePid();await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===2);
 await evaluate("document.querySelector('.pid-list-item').click()");await waitFor(()=>evaluate("!![...document.querySelectorAll('.pid-editor label')].find(e=>e.textContent.includes('审核人（身份未认证）'))"));
 await evaluate("(()=>{const e=[...document.querySelectorAll('.pid-editor label')].find(l=>l.textContent.trim()==='审核人（身份未认证）').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,'合成测试人');e.dispatchEvent(new Event('input',{bubbles:true}))})()");
 await click('确认候选');await waitFor(()=>evaluate("document.body.innerText.includes('已记录审核决定')"));await savePid();
 await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===3);
 console.log('e2e: candidate decision saved');const v3=await api(`/api/assets/drawing/${drawing.id}/versions/3`);assert.equal(v3.snapshot.pid.items[0].status,'confirmed');
 const archived=await fetch(`${origin}/api/drawings/${drawing.id}/versions/3/input-sources/${pageId}/file`);assert.equal(archived.status,200);assert.deepEqual(Buffer.from(await archived.arrayBuffer()),source);
 const tables=await api(`/api/drawings/${drawing.id}/versions/3/tables`);
 assert.equal(tables.projection_version,'8');assert.ok(tables.equipment.rows.length>0&&tables.streams.rows.length>0);
 assert.ok(tables.pid_valves.rows.some(r=>r.status==='已确认候选')||tables.pid_instruments.rows.some(r=>r.status==='已确认候选'));
 const workbook=await fetch(`${origin}/api/drawings/${drawing.id}/versions/3/tables.xlsx`);assert.equal(workbook.status,200);assert.equal(workbook.headers.get('x-aspen-workbook-version'),'4');assert.ok((await workbook.arrayBuffer()).byteLength>1000);
 console.log('e2e: workbook checked');const exported=await api('/api/dxf/export',post({drawing_id:drawing.id,version:3}));assert.equal(exported.geometry_fidelity.web_route,'not-guaranteed');
 const report=await api('/api/dxf/inspect',post({drawing_id:drawing.id,version:3,base64:exported.base64}));assert.equal(report.blocked,false);assert.equal(report.stale,false);assert.equal(report.geometry_fidelity.web_route,'not-guaranteed');assert.deepEqual(report.items,[]);
 assert.equal((await api(`/api/assets/drawing/${drawing.id}`)).version,3);
 await click('流程图');await sleep(700);await evaluate("[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled)?.click()");
 const review=await waitFor(()=>evaluate("[...document.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('未完成布局检查')||t.includes('请重新检查'))"));
 const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-product-synthetic-flow.png',Buffer.from(screenshot.data,'base64'));
 await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.includes('AI 自然语言改图')).click()");await waitFor(()=>evaluate("!!document.querySelector('#proposal-command')"));
 await evaluate("(()=>{const e=document.querySelector('#proposal-command');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(e,'把精馏塔向右移动 50');e.dispatchEvent(new Event('input',{bubbles:true}))})()");await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='本地生成提案'&&!b.disabled)"));await click('本地生成提案');
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='确认应用到草稿') && !!document.querySelector('.proposal-ghost')"));assert.equal((await api(`/api/assets/drawing/${drawing.id}`)).version,3);
 await click('确认应用到草稿');await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('设备已移动')"));await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===4);
 const v4=await api(`/api/assets/drawing/${drawing.id}/versions/4`);assert.deepEqual(v4.snapshot.case,v3.snapshot.case);assert.ok(v4.snapshot.positions['unit:column-01']);
 const archived4=await fetch(`${origin}/api/drawings/${drawing.id}/versions/4/input-sources/${pageId}/file`);assert.equal(archived4.status,200);assert.deepEqual(Buffer.from(await archived4.arrayBuffer()),source);
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));
 await click('流程图');await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"unit:column-01\"]')"));assert.deepEqual((await api(`/api/assets/drawing/${drawing.id}/versions/4`)).snapshot.positions,v4.snapshot.positions);
 console.log(JSON.stringify({status:'PASS',drawing:drawing.id,versions:[1,2,3,4],sourceBytes:source.length,naturalLanguageMove:'preview, confirmed, saved and reopened',candidate:'confirmed but unauthenticated',workbook:'format 4',dxf:'unchanged comparison; web route not guaranteed',review,screenshot:'/tmp/aspen-product-synthetic-flow.png',nativePicker:'not exercised'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
