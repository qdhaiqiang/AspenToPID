// Verify saved candidate baselines and review state transitions in a browser.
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

 await click('P&ID 初稿');await click('生成阀门与仪表候选');
 await waitFor(()=>evaluate("document.querySelectorAll('.pid-list-item').length>0"));
 await evaluate("document.querySelector('.pid-list-item').click()");
 await waitFor(()=>evaluate("!![...document.querySelectorAll('.pid-editor label')].find(e=>e.textContent.includes('审核人（身份未认证）'))"));
 const field=async(label,value)=>evaluate(`(()=>{const e=[...document.querySelectorAll('.pid-editor label')].find(l=>(l.querySelector('span')?.textContent||l.textContent.trim())===${JSON.stringify(label)})?.querySelector('input,textarea');if(!e)throw Error('missing '+${JSON.stringify(label)});Object.getOwnPropertyDescriptor(e.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(value)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 const savePid=()=>evaluate("[...document.querySelectorAll('.pid-panel button')].find(b=>b.textContent.trim()==='保存图纸版本').click()");
 await field('审核人（身份未认证）','合成测试人');await click('确认候选');
 await waitFor(()=>evaluate("document.body.innerText.includes('工艺或候选尚未保存或发生变化')"));
 assert.equal((await api(`/api/assets/drawing/${row.id}`)).version,1);
 await savePid();await waitFor(async()=>(await api(`/api/assets/drawing/${row.id}`)).version===2);await sleep(300);
 const saved=await api(`/api/assets/drawing/${row.id}/versions/2`),tamper=structuredClone(saved.snapshot);
 for(const p of [tamper.pid,tamper.drawing_book.sheets.find(s=>s.id===tamper.drawing_book.active_id).snapshot.pid]){p.items[0].function='未经保存的修改';p.items[0].status='confirmed';p.items[0].reviewer='合成测试人'}
 const rejected=await fetch(`${origin}/api/assets/drawing/${row.id}/versions`,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({expected_version:2,snapshot:tamper,message:'绕过界面'})});
 assert.equal(rejected.status,422,await rejected.clone().text());assert.equal((await api(`/api/assets/drawing/${row.id}`)).version,2);
 await click('确认候选');await waitFor(()=>evaluate("document.body.innerText.includes('已记录审核决定')"));await savePid();
 await waitFor(async()=>(await api(`/api/assets/drawing/${row.id}`)).version===3);await sleep(300);
 await field('候选功能','测试修订功能');await click('应用字段修改');await waitFor(()=>evaluate("document.body.innerText.includes('候选退回待复核')"));
 await click('确认候选');await waitFor(()=>evaluate("document.body.innerText.includes('工艺或候选尚未保存或发生变化')"));
 await savePid();await waitFor(async()=>(await api(`/api/assets/drawing/${row.id}`)).version===4);await sleep(300);
 await click('确认候选');await waitFor(()=>evaluate("document.body.innerText.includes('已记录审核决定')"));await savePid();
 await waitFor(async()=>(await api(`/api/assets/drawing/${row.id}`)).version===5);
 const v2=await api(`/api/assets/drawing/${row.id}/versions/2`),v3=await api(`/api/assets/drawing/${row.id}/versions/3`),v4=await api(`/api/assets/drawing/${row.id}/versions/4`),v5=await api(`/api/assets/drawing/${row.id}/versions/5`);
 assert.deepEqual([v2,v3,v4,v5].map(v=>v.snapshot.pid.items[0].status),['proposed','confirmed','needs-review','confirmed']);
 assert.equal(v5.snapshot.pid.items[0].function,'测试修订功能');assert.equal(v5.snapshot.pid.items[0].reviewer,'合成测试人');
 await evaluate("document.querySelector('.pid-workarea').scrollIntoView({block:'start'})");await sleep(300);
 const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-pid-review-baseline.png',Buffer.from(screenshot.data,'base64'));
 const svg=await evaluate("new XMLSerializer().serializeToString(document.querySelector('[data-testid=pid-graph] svg'))");assert.ok(svg);await writeFile('/tmp/aspen-pid-review-baseline.svg',svg);
 console.log(JSON.stringify({status:'PASS',drawing:row.id,versions:[2,3,4,5],statuses:['proposed','confirmed','needs-review','confirmed'],apiTampering:'422',identity:'unauthenticated',screenshot:'/tmp/aspen-pid-review-baseline.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
