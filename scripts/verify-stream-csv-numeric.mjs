// Verify CSV numeric validation using real files and an isolated browser profile.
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

 await click('绘图依据');await waitFor(()=>evaluate("document.body.innerText.includes('导入物流 CSV')"));await openSummary('导入物流 CSV');
 const bad=join(dir,'underflow.csv'),good=join(dir,'valid.csv');
 await writeFile(bad,'stream_id,mass_fraction:methanol,mass_fraction:water\nfeed,1e-999,1\n');
 await writeFile(good,'stream_id,temperature_C\nfeed,25\n');
 const doc=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'input[accept=".csv,text/csv"]'});assert.ok(input.nodeId);
 await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[bad]});
 await waitFor(()=>evaluate("document.body.innerText.includes('数值溢出、非零下溢或超出安全整数范围')"));
 assert.equal(await evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='确认应用 CSV 到草稿')"),false);
 assert.deepEqual((await api(`/api/assets/drawing/${row.id}/versions/1`)).snapshot,before.snapshot);
 await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[good]});
 await waitFor(()=>evaluate("document.body.innerText.includes('298.15') && document.body.innerText.includes('确认应用 CSV 到草稿')"));
 await click('确认应用 CSV 到草稿');await waitFor(()=>evaluate("document.body.innerText.includes('CSV 已应用到草稿')"));
 await click('图纸版本');await sleep(200);await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${row.id}`)).version===2);
 const saved=await api(`/api/assets/drawing/${row.id}/versions/2`),feed=saved.snapshot.case.streams.find(s=>s.id==='feed');
 assert.equal(feed.temperature_k,298.15);assert.match(feed.field_provenance.temperature_k.source_reference,/CSV 第 2 行/);
 assert.deepEqual((await api(`/api/assets/drawing/${row.id}/versions/1`)).snapshot,before.snapshot);
 await click('流程图');await sleep(700);
 await evaluate("[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled)?.click()");
 const review=await waitFor(()=>evaluate("[...document.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('未完成布局检查')||t.includes('请重新检查'))"));
 const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-stream-csv-numeric.png',Buffer.from(screenshot.data,'base64'));
 console.log(JSON.stringify({status:'PASS',drawing:row.id,invalid:'nonzero underflow rejected',valid:'25 C → 298.15 K',source:'CSV row 2',review,screenshot:'/tmp/aspen-stream-csv-numeric.png',nativePicker:'not exercised'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
