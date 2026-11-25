// Synthetic branch port direction change, occupied rejection and persistence.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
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
 await click('绘图依据');await openSummary('支路临时预览');
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='从已保存图页创建临时预览'&&!e.disabled)"));
 await click('从已保存图页创建临时预览');
 await waitFor(()=>evaluate("document.body.innerText.includes('已创建临时预览') && !!document.querySelector('[data-testid=branch-preview-graph] .x6-node')"));
 await evaluate(`(()=>{const original=window.fetch.bind(window);window.fetch=async(...args)=>{const r=await original(...args);if(args[0]==='/api/pfd/branch-edit-preview'){window.__branchResults=window.__branchResults||[];window.__branchResults.push(await r.clone().json())}return r}})()`);
 await openSummary('新增连接点');await fill('新增连接点', [['连接点 ID','direction-j'],['连接点名称','合成连接点'],['来源依据（未知可留空）','合成连接点来源'],['端口 1 ID','in'],['端口 1 方向','in'],['端口 2 ID','out'],['端口 2 方向','out']]);
 await click('将连接点加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（1/100）')"));await click('核对并应用整组预览');await waitFor(()=>evaluate("document.body.innerText.includes('1 个连接点 · 9 条物流')"));
 await openSummary('增删连接点端口');await fill('增删连接点端口', [['连接点','direction-j'],['端口 ID','out'],['新增或修改后的方向','in']]);
 await click('将端口方向修改加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('请选择连接点，并填写端口 ID、新方向和修改依据')"));
 await fill('增删连接点端口', [['修改依据','合成方向依据']]);await click('将端口方向修改加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（1/100）')"));
 await click('核对并应用整组预览');await waitFor(()=>evaluate("window.__branchResults.at(-1)?.candidate?.junctions[0]?.ports.find(p=>p.id==='out')?.direction==='in'"));
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='撤销上一步预览'&&!e.disabled)"));await click('撤销上一步预览');await waitFor(()=>evaluate("document.body.innerText.includes('已撤销上一步临时预览')"));
 await click('重做上一步预览');await waitFor(()=>evaluate("document.body.innerText.includes('已重做上一步临时预览')"));
 await openSummary('新增物流');await fill('新增物流', [['物流 ID','incoming'],['物流名称','合成入口'],['来源','boundary'],['去向','junction|direction-j|out'],['来源依据','合成入口依据']]);
 await click('将物流加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（1/100）')"));await click('核对并应用整组预览');await waitFor(()=>evaluate("document.body.innerText.includes('1 个连接点 · 10 条物流')"));
 await fill('增删连接点端口', [['连接点','direction-j'],['端口 ID','out'],['新增或修改后的方向','out'],['修改依据','合成反例']]);
 await click('将端口方向修改加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（1/100）')"));await click('核对并应用整组预览');
 await waitFor(()=>evaluate("document.body.innerText.includes('端口仍有物流连接，请先明确调整端点')"));await evaluate("document.querySelector('.branch-staged li button').click()");
 await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（0/100）')"));
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='草稿名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,'端口方向草稿');e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存支路草稿');await waitFor(()=>evaluate("document.body.innerText.includes('支路草稿已保存')"));
 const list=await api(`/api/drawings/${row.id}/branch-drafts`);const record=await api(`/api/drawings/${row.id}/branch-drafts/${list.items[0].id}`);
 const change=record.changes.find(c=>c.action==='change-junction-port-direction');assert.deepEqual([change.before,change.after,change.reason],['out','in','合成方向依据']);
 assert.equal(record.candidate.junctions[0].ports.find(p=>p.id==='out').direction,'in');assert.deepEqual(record.candidate.junctions[0].source,{origin:'manual',source_reference:'合成连接点来源'});
 await sleep(1200);let layout='';for(let i=0;i<4;i++){await evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review button')].find(e=>e.textContent==='检查当前布局'&&!e.disabled)?.click()");layout=await waitFor(()=>evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('请重新检查')||t.includes('检查失败'))"));if(layout.includes('检查完成'))break;await sleep(1400)}
 assert.ok(layout.includes('检查完成'),layout);await evaluate("document.querySelector('.branch-preview-shell').scrollIntoView({block:'center'})");await sleep(300);
 const image=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-branch-port-direction.png',Buffer.from(image.data,'base64'));
 const after=await api(`/api/assets/drawing/${row.id}`);assert.equal(after.version,1);assert.deepEqual(after.snapshot,before.snapshot);
 console.log(JSON.stringify({status:'PASS',drawing:row.id,reason:'required and stored',occupied:'rejected',undoRedo:'verified',layout,version:1,screenshot:'/tmp/aspen-branch-port-direction.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
