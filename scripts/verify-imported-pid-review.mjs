// Verify that imported P&ID decisions remain visible as unverified declarations.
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

 const seed=structuredClone(before.snapshot),candidate=(await api(`/api/drawings/${row.id}/versions/1/pid-candidates`)).pid;
 candidate.items[0].status='confirmed';candidate.items[0].reviewer='输入方声明人员';seed.pid=structuredClone(candidate);
 seed.drawing_book.sheets.find(s=>s.id===seed.drawing_book.active_id).snapshot.pid=structuredClone(candidate);
 const importedName=`合成导入候选 ${Date.now()}`;
 const result=await fetch(`${origin}/api/assets/drawing`,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({name:importedName,snapshot:seed,message:'输入方已有记录'})});
 assert.equal(result.status,201,await result.clone().text());const imported=await result.json();
 const basis=await api(`/api/drawings/${imported.id}/versions/1/basis`);
 assert.equal(basis.evidence.report_version,'1.11.0');assert.ok(basis.evidence.issues.some(x=>x.code==='PID_DECISION_UNVERIFIED'));
 await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(importedName)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(importedName)}).parentElement.parentElement.querySelector('button').click()`);
 await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(importedName)}`));
 await click('P&ID 初稿');await waitFor(()=>evaluate("document.body.innerText.includes('候选决定的人员身份未认证')"));
 assert.ok(await evaluate("document.body.innerText.includes('输入或首版已有记录的来源未核实')"));
 await click('绘图依据');await waitFor(()=>evaluate("document.body.innerText.includes('版本与数据门禁')"));await openSummary('版本与数据门禁');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='检查已保存版本'&&!b.disabled)"));await click('检查已保存版本');await waitFor(()=>evaluate("document.body.innerText.includes('保存时检查器：1.11.0')"));
 await evaluate("(()=>{for(const e of document.querySelectorAll('.basis-gate details'))e.open=true})()");
 await waitFor(()=>evaluate("document.body.innerText.includes('输入或首版已有记录的来源未核实，不能作为工程签署')"));
 const after=await api(`/api/assets/drawing/${imported.id}/versions/1`);assert.equal(after.snapshot.pid.items[0].status,'confirmed');assert.equal(after.snapshot.pid.items[0].reviewer,'输入方声明人员');
 console.log(JSON.stringify({status:'PASS',drawing:imported.id,reportVersion:'1.11.0',candidateStatus:'confirmed',provenance:'input declaration not verified',originalPreserved:true}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
