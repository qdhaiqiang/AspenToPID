// P&ID candidate and table verification for the reference case.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {resolve,join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190').replace(/\/$/,'');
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
 await evaluate("window.confirm=()=>true");console.log("e2e: importing reference PFD");
 const sourcePath=resolve(process.argv[2]||'');if(!process.argv[2])throw Error('请传入参考 PFD JSON');const source=await readFile(sourcePath),model=JSON.parse(source);
 const doc=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'input[type=file]'});await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[sourcePath]});
 await waitFor(()=>evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent.includes('首次保存会同时归档源文件'))"),60000);await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 const name=`参考图 P&ID 候选验证 ${Date.now()}`;await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const drawing=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 await click('P&ID 初稿');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='生成阀门与仪表候选'&&!b.disabled)"));await click('生成阀门与仪表候选');
 await waitFor(()=>evaluate("document.querySelectorAll('.pid-list-item').length===62"),60000);const candidateCount=await evaluate("document.querySelectorAll('.pid-list-item').length");
 await evaluate("[...document.querySelectorAll('.pid-panel button')].find(b=>b.textContent.trim()==='保存图纸版本').click()");await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===2,60000);
 const v2=await api(`/api/assets/drawing/${drawing.id}/versions/2`);assert.deepEqual(v2.snapshot.case,model);assert.equal(v2.snapshot.pid.items.length,62);
 assert.ok(v2.snapshot.pid.items.every(c=>c.status==='proposed' && c.reviewer===null && model.streams.some(s=>s.id===c.stream_id)));
 const basis=await api(`/api/drawings/${drawing.id}/versions/2/basis`);assert.ok(basis.evidence.pages.some(p=>p.engineering_basis?.controls?.includes('FIC-101')));
 const tables=await api(`/api/drawings/${drawing.id}/versions/2/tables`);assert.equal(tables.equipment.rows.length,9);assert.equal(tables.streams.rows.length,31);assert.equal(tables.pid_valves.rows.length,31);assert.equal(tables.pid_instruments.rows.length,31);const feed=tables.streams.rows.find(s=>s.id==='S-101');assert.equal(feed.boundary_material,'混合二醇粗料');assert.equal(feed.boundary_location,'上游配料工序');assert.equal(feed.boundary_area,'ISBL');assert.ok(feed.boundary_source.includes('sha256:'));
 const workbook=await fetch(`${origin}/api/drawings/${drawing.id}/versions/2/tables.xlsx`);assert.equal(workbook.status,200);assert.ok((await workbook.arrayBuffer()).byteLength>1000);
 await sleep(1000);const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-reference-pid.png',Buffer.from(screenshot.data,'base64'));
 console.log(JSON.stringify({status:'PASS',drawing:drawing.id,candidates:candidateCount,version:2,equipment:9,streams:31,valves:31,instruments:31,candidateStatus:'proposed',engineeringApproval:'not performed',screenshot:'/tmp/aspen-reference-pid.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
