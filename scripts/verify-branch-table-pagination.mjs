// Synthetic 26-stream branch table pagination and complete CSV export.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm,readdir} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190/').replace(/\/$/,'');
const dir=await mkdtemp(join(tmpdir(),'aspen-branch-ui-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('Timed out waiting for browser state')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;pending.set(n,{done,fail});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
async function api(path){const r=await fetch(origin+path);if(!r.ok)throw Error(`HTTP ${r.status}`);return r.json()}
let child,browser;
try{
 const prior=new Set((await api('/api/assets/drawing')).items.map(x=>x.id));
 child=spawn(chrome,['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
 const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
 browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json();const page=await cdp(target.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:1500,height:1050,deviceScaleFactor:1,mobile:false});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 const click=text=>evaluate(`[...document.querySelectorAll('button')].find(e=>e.textContent.trim()===${JSON.stringify(text)}&&!e.disabled)?.click()`);
 const openSummary=text=>evaluate(`(()=>{const e=[...document.querySelectorAll('summary')].find(x=>x.textContent.trim().startsWith(${JSON.stringify(text)}));if(e&&!e.parentElement.open)e.click()})()`);
 async function fill(section, pairs){
  await evaluate(`(()=>{const d=[...document.querySelectorAll('details')].find(e=>e.querySelector(':scope > summary')?.textContent.trim()===${JSON.stringify(section)});for(const [label,value] of ${JSON.stringify(pairs)}){const e=[...d.querySelectorAll('label')].find(l=>l.querySelector('span')?.textContent===label)?.querySelector('input,select');if(!e)throw Error('missing '+label);const proto=e.tagName==='SELECT'?HTMLSelectElement.prototype:HTMLInputElement.prototype;Object.getOwnPropertyDescriptor(proto,'value').set.call(e,value);e.dispatchEvent(new Event(e.tagName==='SELECT'?'change':'input',{bubbles:true}))}})()`);
  await sleep(150);
 }
 await waitFor(()=>evaluate("document.querySelectorAll('.x6-node[data-cell-id^=\"unit:\"]').length===5"));
 const name=`合成支路草稿 ${Date.now()}`;
 await click('图纸版本');
 await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');
 const row=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 const before=await api(`/api/assets/drawing/${row.id}/versions/1`);
 const source={origin:'manual',source_reference:'合成分页依据'};
 const ports=Array.from({length:17},(_,i)=>({id:`out-${i+1}`,direction:'out'}));
 const operations=[{action:'add-junction',junction:{id:'pagination-j',name:'合成分页连接点',source:{origin:'unknown',source_reference:null},ports}},
  ...ports.map((port,i)=>({action:'add-stream',stream:{id:`pagination-${String(i+1).padStart(2,'0')}`,name:`合成分页物流 ${i+1}`,from:{junction_id:'pagination-j',port_id:port.id},to:null,
   temperature_k:null,pressure_pa_abs:null,mass_flow_kg_h:null,mass_fractions:null,field_provenance:{name:source,from:source,to:source}}}))];
 const save=await fetch(`${origin}/api/drawings/${row.id}/versions/1/branch-drafts`,{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify({page_id:before.snapshot.drawing_book.active_id,client_draft_id:crypto.randomUUID(),name:'分页草稿',events:[{kind:'apply',operations}]})});
 assert.equal(save.status,201,await save.clone().text());const record=await save.json();
 await click('绘图依据');await openSummary('支路临时预览');await click('刷新支路草稿列表');await waitFor(()=>evaluate("document.body.innerText.includes('分页草稿')"));await click('预览草稿表格');
 await waitFor(()=>evaluate("document.body.innerText.includes('1–20 / 26') && document.body.innerText.includes('pagination-11')"));
 assert.equal(await evaluate("document.body.innerText.includes('pagination-17')"),false);
 await click('下一页');await waitFor(()=>evaluate("document.body.innerText.includes('21–26 / 26') && document.body.innerText.includes('pagination-17')"));
 await click('设备表');await waitFor(()=>evaluate("document.body.innerText.includes('支路草稿设备表（预览）') && document.body.innerText.includes('1–5 / 5')"));
 await click('物流表');await waitFor(()=>evaluate("document.body.innerText.includes('1–20 / 26')"));
 await browser.send('Browser.setDownloadBehavior',{behavior:'allow',downloadPath:dir});await evaluate("[...document.querySelectorAll('a')].find(e=>e.textContent==='下载草稿物流 CSV').click()");
 const file=await waitFor(async()=>(await readdir(dir)).find(n=>n==='branch-draft-preview-streams.csv'));const csv=await readFile(join(dir,file),'utf8');
 assert.ok(csv.includes('pagination-01')&&csv.includes('pagination-17'));assert.equal(csv.trimEnd().split('\r\n').length,28);
 const after=await api(`/api/assets/drawing/${row.id}`);assert.equal(after.version,1);assert.deepEqual(after.snapshot,before.snapshot);
 console.log(JSON.stringify({status:'PASS',drawing:row.id,draft:record.id,rows:26,pages:[20,6],download:'all rows',version:1}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
