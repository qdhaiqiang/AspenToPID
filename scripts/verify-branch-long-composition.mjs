// Verify long composition provenance through the branch draft UI and replay.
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

 const seed=structuredClone(before.snapshot);
 const extra=Array.from({length:30},(_,i)=>({id:`long${String(i).padStart(2,'0')}-${'x'.repeat(70)}`,name:`长组分 ${i}`,cas:null}));
 for(const model of [seed.case,seed.drawing_book.sheets.find(s=>s.id===seed.drawing_book.active_id).snapshot.case]){
  model.provenance.origin='manual';model.simulation.run_status='unknown';model.components.push(...structuredClone(extra));
  Object.assign(model.streams.find(s=>s.id==='feed').mass_fractions,Object.fromEntries(extra.map(c=>[c.id,0])));
 }
 const original=seed.case.streams.find(s=>s.id==='feed').mass_fractions;assert.ok(JSON.stringify(original).length>2000);
 const saved=await fetch(`${origin}/api/assets/drawing/${row.id}/versions`,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({expected_version:1,snapshot:seed,message:'合成长组成'})});
 assert.equal(saved.status,201,await saved.clone().text());const v2=await api(`/api/assets/drawing/${row.id}/versions/2`);
 await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);
 await sleep(200);await click('确认替换');await sleep(200);await click('绘图依据');await openSummary('支路临时预览');
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='从已保存图页创建临时预览'&&!e.disabled)"));
 await click('从已保存图页创建临时预览');await waitFor(()=>evaluate("document.body.innerText.includes('已创建临时预览')"));
 await openSummary('修改物流组成');await fill('修改物流组成',[['物流','feed'],['组成修改依据','长组成合成依据']]);
 await click('载入当前物流组成');await waitFor(()=>evaluate("document.body.innerText.includes('甲醇 [methanol] 质量分数')"));
 await fill('修改物流组成',[['甲醇 [methanol] 质量分数','0.4'],['水 [water] 质量分数','0.6']]);
 await click('下一页组成');await waitFor(()=>evaluate("document.body.innerText.includes('长组分 29')"));
 await click('将组成修改加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（1/100）')"));
 await click('核对并应用整组预览');await waitFor(()=>evaluate("document.body.innerText.includes('整组变更已加入临时预览')"));
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='草稿名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,'长组成草稿');e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存支路草稿');await waitFor(()=>evaluate("document.body.innerText.includes('支路草稿已保存')"));
 const list=await api(`/api/drawings/${row.id}/branch-drafts`),item=list.items.find(x=>x.name==='长组成草稿');assert.ok(item);
 const opened=await api(`/api/drawings/${row.id}/branch-drafts/${item.id}`),feed=opened.candidate.streams.find(s=>s.id==='feed');
 assert.equal(opened.replay_verified,true);assert.equal(opened.replay_version,'1.12.0');assert.deepEqual(JSON.parse(feed.field_provenance.mass_fractions.original_json),original);
 assert.equal(feed.mass_fractions.methanol,0.4);assert.equal(feed.mass_fractions.water,0.6);assert.equal(feed.mass_fractions[extra[29].id],0);
 await click('刷新支路草稿列表');await waitFor(()=>evaluate("document.body.innerText.includes('长组成草稿')"));
 await evaluate(`(()=>{window.confirm=()=>true;const li=[...document.querySelectorAll('.branch-preview-panel > .branch-staged li')].find(x=>x.innerText.includes('长组成草稿'));[...li.querySelectorAll('button')].find(b=>b.textContent==='打开草稿').click()})()`);
 await waitFor(()=>evaluate("document.body.innerText.includes('草稿已恢复')"));await click('撤销上一步预览');
 await waitFor(()=>evaluate("document.body.innerText.includes('已重放并撤销保存前的上一步预览')"));await click('重做上一步预览');
 await waitFor(()=>evaluate("document.body.innerText.includes('已重做上一步临时预览') || document.body.innerText.includes('已重放并重做上一步预览')"));
 const after=await api(`/api/assets/drawing/${row.id}`);assert.equal(after.version,2);assert.deepEqual(after.snapshot,v2.snapshot);
 await sleep(1000);await evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review button')].find(e=>e.textContent==='检查当前布局'&&!e.disabled)?.click()");
 const review=await waitFor(()=>evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('未完成布局检查')||t.includes('请重新检查'))"));
 await evaluate("document.querySelector('.branch-preview-shell').scrollIntoView({block:'start'})");await sleep(300);
 const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-long-composition.png',Buffer.from(screenshot.data,'base64'));
 console.log(JSON.stringify({status:'PASS',drawing:row.id,draft:item.id,originalCharacters:feed.field_provenance.mass_fractions.original_json.length,components:extra.length+2,replay:opened.replay_version,review,screenshot:'/tmp/aspen-long-composition.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
