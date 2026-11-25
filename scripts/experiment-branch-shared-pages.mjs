import {spawn} from 'node:child_process';
import {mkdtemp,readFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
if (process.env.ASPEN_TEST_ALLOW_WRITES !== '1' || !process.env.ASPEN_TEST_URL) throw new Error('Set ASPEN_TEST_URL to an isolated test service and ASPEN_TEST_ALLOW_WRITES=1; this script creates test drawings.');
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3285').replace(/\/$/,'');
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const dir=await mkdtemp(join(tmpdir(),'aspen-book-promotion-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('Timed out')}
async function api(path){const r=await fetch(origin+path);if(!r.ok)throw Error(`HTTP ${r.status}`);return r.json()}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id,timer=setTimeout(()=>{pending.delete(n);fail(Error('CDP timeout: '+method))},15000);pending.set(n,{done:v=>{clearTimeout(timer);done(v)},fail:e=>{clearTimeout(timer);fail(e)}});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
let child,browser;
try{
 const list=(await api('/api/assets/drawing')).items;
 let source;
 for(const row of list.filter(x=>x.name.startsWith('合成支路草稿'))){const v=await api(`/api/assets/drawing/${row.id}?branch_model=1`);if(v.snapshot.case.schema_version==='0.3.0'&&v.snapshot.drawing_book&&!v.snapshot.pid){source=v;break}}
 assert.ok(source,'requires isolated synthetic branch book');
 const snapshot=structuredClone(source.snapshot),pageId=snapshot.drawing_book.active_id;
 assert.equal(snapshot.drawing_book.sheets.length,1);
 const name=`合成共享图页 ${Date.now()}`;
 const response=await fetch(origin+'/api/assets/drawing?branch_model=1',{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify({name,snapshot,shared_assignments:{[pageId]:'model-a'}})});
 assert.equal(response.status,201);const before=await response.json(),targetDrawing={id:before.id,name};
 child=spawn(chrome,['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
 const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
 browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const t=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json();const page=await cdp(t.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:1500,height:1050,deviceScaleFactor:1,mobile:false});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 const click=text=>evaluate(`[...document.querySelectorAll('button')].find(e=>e.textContent.trim()===${JSON.stringify(text)}&&!e.disabled)?.click()`);
 await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');
 await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(targetDrawing.name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(targetDrawing.name)}).parentElement.parentElement.querySelector('button').click()`);
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='确认替换')"));await click('确认替换');
 await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(targetDrawing.name)}`));
 await evaluate('window.confirm=()=>true');await click('图册与图签');
 await waitFor(()=>evaluate("!!document.querySelector('.book-graph[data-ready=true] [data-cell-id=\"junction:junction-ui\"]')"));
 await evaluate("document.querySelector('details.sheet-add summary')?.click()");await click('新建 P&ID 图页');
 const added=await waitFor(async()=>{const d=await api(`/api/assets/drawing/${targetDrawing.id}?branch_model=1`);return d.version===2?d:null});
 assert.equal(added.snapshot.drawing_book.sheets.length,2);const addedId=added.snapshot.drawing_book.active_id;
 assert.equal(added.shared_model.page_models[addedId],'model-a');assert.deepEqual(added.snapshot.case,before.snapshot.case);assert.equal(added.snapshot.pid,null);
 await click('图册与图签');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='删除当前图页'&&!e.disabled)"));await click('删除当前图页');
 const removed=await waitFor(async()=>{const d=await api(`/api/assets/drawing/${targetDrawing.id}?branch_model=1`);return d.version===3?d:null});
 assert.equal(removed.snapshot.drawing_book.sheets.length,1);assert.deepEqual(removed.shared_model.page_models,before.shared_model.page_models);
 assert.deepEqual((await api(`/api/assets/drawing/${targetDrawing.id}/versions/1?branch_model=1`)).snapshot,before.snapshot);
 console.log(JSON.stringify({status:'PASS',sharedPageAddRemove:true,oldVersionPreserved:true,sourceModelUnchanged:true}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
