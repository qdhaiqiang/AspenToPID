// Synthetic P&ID reference blocker; no real engineering approval is implied.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190').replace(/\/$/,'');
const manyBlockers=process.env.ASPEN_BRANCH_MANY_BLOCKERS==='1';
const dir=await mkdtemp(join(tmpdir(),'aspen-branch-block-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('timeout')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;pending.set(n,{done,fail});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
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
 await waitFor(()=>evaluate("document.querySelectorAll('.x6-node[data-cell-id^=\"unit:\"]').length===5"));
 await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 const baseName=`模拟阻断基准 ${crypto.randomUUID()}`;
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(baseName)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const base=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===baseName));
 const before=await api(`/api/assets/drawing/${base.id}/versions/1`),pid=await api(`/api/drawings/${base.id}/versions/1/pid-candidates`);
 const snap=structuredClone(before.snapshot);snap.case.provenance.origin='manual';snap.case.simulation.run_status='unknown';
 const first=snap.drawing_book.sheets[0];first.snapshot.case=structuredClone(snap.case);
 const second=structuredClone(first);second.id='pid-block';second.kind='pid';second.title='合成候选页';second.snapshot.pid=pid.pid;
 if(manyBlockers){const sample=pid.pid.items.find(x=>x.id==='v-feed');second.snapshot.pid.items=Array.from({length:25},(_,i)=>({...sample,id:`v-feed-${String(i).padStart(2,'0')}`}));}
 snap.drawing_book.sheets.push(second);
 const name=`支路引用阻断 ${crypto.randomUUID()}`,shared=await api('/api/assets/drawing',post({name,snapshot:snap,shared_assignments:{[first.id]:'a','pid-block':'a'}}));
 const draft=await api(`/api/drawings/${shared.id}/versions/1/branch-drafts`,post({page_id:first.id,client_draft_id:crypto.randomUUID(),name:'删除被引用物流',events:[{kind:'apply',operations:[{action:'remove-stream',id:'feed',reason:'合成删除测试'}]}]}));
 const result=await api(`/api/drawings/${shared.id}/branch-drafts/${draft.id}/application-preview`);
 assert.equal(result.available,false);assert.ok(!('snapshot' in result));assert.equal(result.blockers.length,manyBlockers?25:2);
 if(!manyBlockers)assert.deepEqual(new Set(result.blockers.map(x=>x.candidate_id)),new Set(['v-feed','i-feed']));
 await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);
 await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));
 await click('绘图依据');await evaluate("(()=>{const e=[...document.querySelectorAll('summary')].find(x=>x.textContent.trim().startsWith('支路临时预览'));if(e&&!e.parentElement.open)e.click()})()");
 await click('刷新支路草稿列表');await waitFor(()=>evaluate("document.body.innerText.includes('删除被引用物流')"));await click('模拟跨页应用');
 const panel="[...document.querySelectorAll('.branch-preview-panel > .branch-staged')].find(e=>e.querySelector('h4')?.textContent==='跨页应用模拟（只读）')";
 await waitFor(()=>evaluate(`${panel}?.innerText.includes('模拟被阻断')`));const text=await evaluate(`${panel}.innerText`);
 assert.ok(text.includes('pid-block')&&text.includes('v-feed')&&text.includes('物流 feed'),text);
 if(manyBlockers){
  assert.ok(text.includes('共 25 项阻断')&&text.includes('v-feed-00')&&text.includes('v-feed-19')&&!text.includes('v-feed-24'),text);
  assert.equal(await evaluate(`${panel}.querySelectorAll('li').length`),20);
  await click('下一页阻断');await waitFor(()=>evaluate(`${panel}?.innerText.includes('v-feed-24')`));
  assert.equal(await evaluate(`${panel}.querySelectorAll('li').length`),5);assert.ok(!(await evaluate(`${panel}.innerText`)).includes('v-feed-00'));
  await click('上一页阻断');await waitFor(()=>evaluate(`${panel}?.innerText.includes('v-feed-00')`));
 }else assert.ok(text.includes('i-feed'),text);
 await evaluate(`${panel}.scrollIntoView({block:'center'})`);await sleep(300);const shot=await page.send('Page.captureScreenshot',{format:'png'}),screenshot=manyBlockers?'/tmp/aspen-branch-simulation-block-many.png':'/tmp/aspen-branch-simulation-block.png';await writeFile(screenshot,Buffer.from(shot.data,'base64'));
 const after=await api(`/api/assets/drawing/${shared.id}`);assert.equal(after.version,1);assert.deepEqual(after.snapshot,snap);
 console.log(JSON.stringify({status:'PASS',drawing:shared.id,blockers:result.blockers.length,pagination:manyBlockers?'20+5':'not needed',version:1,screenshot}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
