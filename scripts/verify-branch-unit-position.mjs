// Synthetic browser round-trip for isolated server-side branch drafts; formal drawing stays unchanged.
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
 await openSummary('新增连接点');
 await fill('新增连接点', [['连接点 ID','junction-ui'],['连接点名称','合成连接点'],['端口 1 ID','in'],['端口 1 方向','in'],['端口 2 ID','out-a'],['端口 2 方向','out'],['端口 3 ID','out-b'],['端口 3 方向','out']]);
 await click('将连接点加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（1/100）')"));
 assert.equal(await evaluate("!!document.querySelector('[data-testid=branch-preview-graph] [data-cell-id=\"junction:junction-ui\"]')"),false);
 await openSummary('重连已有物流');
 await fill('重连已有物流', [['物流','feed'],['修改端点','to'],['明确的新端点','junction|junction-ui|in'],['修改依据','合成拓扑依据']]);
 await click('将重连加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（2/100）')"));
 await openSummary('新增物流');
 await fill('新增物流', [['物流 ID','ui-branch-a'],['物流名称','合成支路 A'],['来源','junction|junction-ui|out-a'],['去向','unit|column-01|feed'],['来源依据','合成来源 A']]);
 await click('将物流加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（3/100）')"));
 await fill('新增物流', [['物流 ID','ui-branch-b'],['物流名称','合成支路 B'],['来源','junction|junction-ui|out-b'],['去向','boundary'],['来源依据','合成来源 B']]);
 await click('将物流加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（4/100）')"));
 await click('核对并应用整组预览');
 await waitFor(()=>evaluate("document.body.innerText.includes('整组变更已加入临时预览') && !!document.querySelector('[data-testid=branch-preview-graph] [data-cell-id=\"junction:junction-ui\"]')"));
 const result=await evaluate('window.__branchResults.at(-1)');assert.equal(result.valid,true);assert.equal(result.changes.length,4);
 const feed=result.candidate.streams.find(s=>s.id==='feed');assert.deepEqual(feed.to,{junction_id:'junction-ui',port_id:'in'});
 assert.deepEqual(JSON.parse(feed.field_provenance.to.original_json),before.snapshot.case.streams.find(s=>s.id==='feed').to);
 assert.equal(result.candidate.streams.find(s=>s.id==='ui-branch-a').mass_flow_kg_h,null);
 assert.ok(await evaluate("document.body.innerText.includes('1 个连接点 · 11 条物流')"));
 const selector='[data-testid="branch-preview-graph"] [data-cell-id="unit:column-01"]';
 await evaluate(`document.querySelector(${JSON.stringify(selector)}).scrollIntoView({block:'center'})`);await sleep(300);
 const transform=()=>evaluate(`document.querySelector(${JSON.stringify(selector)})?.getAttribute('transform')`);
 const start=await transform();const point=await evaluate(`(()=>{const r=document.querySelector(${JSON.stringify(selector)}).getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height/2}})()`);
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:point.x,y:point.y});
 await page.send('Input.dispatchMouseEvent',{type:'mousePressed',x:point.x,y:point.y,button:'left',buttons:1,clickCount:1});
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:point.x+90,y:point.y+40,button:'left',buttons:1});
 await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:point.x+90,y:point.y+40,button:'left',buttons:0,clickCount:1});
 await waitFor(()=>evaluate("document.body.innerText.includes('设备位置已更新')"));
 const end=await waitFor(async()=>{const v=await transform();return v&&v!==start?v:null});
 await click('撤销上一步预览');await waitFor(async()=>(await transform())===start);
 await click('重做上一步预览');await waitFor(async()=>(await transform())===end);
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='草稿名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,'设备位置测试');e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存支路草稿');await waitFor(()=>evaluate("document.body.innerText.includes('支路草稿已保存')"));
 const list=await api(`/api/drawings/${row.id}/branch-drafts`);assert.equal(list.items.length,1);
 const record=await api(`/api/drawings/${row.id}/branch-drafts/${list.items[0].id}?branch_unit_positions=1`);assert.ok(record.unit_positions['column-01']);assert.equal(record.replay_verified,true);
 const legacy=await api(`/api/drawings/${row.id}/branch-drafts/${list.items[0].id}`);assert.equal(legacy.replay_verified,false);assert.ok(legacy.note.includes('未声明支持'));
 const impact=await api(`/api/drawings/${row.id}/branch-drafts/${list.items[0].id}/application-preview`);assert.equal(impact.available,true);
 const candidate=await api(`/api/drawings/${row.id}/branch-drafts/${list.items[0].id}/application-preview/pages/${record.page_id}`);
 assert.deepEqual(candidate.snapshot.positions['unit:column-01'],record.unit_positions['column-01']);
 assert.deepEqual((await api(`/api/assets/drawing/${row.id}/versions/1`)).snapshot,before.snapshot);
 await evaluate('location.reload()');await waitFor(()=>evaluate("document.querySelectorAll('.x6-node[data-cell-id^=\"unit:\"]').length===5"));
 await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);
 await sleep(200);await click('确认替换');await sleep(200);await click('绘图依据');await openSummary('支路临时预览');
 await click('刷新支路草稿列表');await waitFor(()=>evaluate("document.body.innerText.includes('请选择与当前图页和版本一致的草稿')"));
 await click('打开草稿');await waitFor(()=>evaluate("document.body.innerText.includes('草稿已恢复')"));await waitFor(async()=>(await transform())===end);
 await click('撤销上一步预览');await waitFor(()=>evaluate("document.body.innerText.includes('已重放并撤销保存前的上一步预览')"));await waitFor(async()=>(await transform())===start);
 await click('重做上一步预览');await waitFor(()=>evaluate("document.body.innerText.includes('已重放并重做上一步预览')"));await waitFor(async()=>(await transform())===end);
 await sleep(1000);
 await evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review button')].find(e=>e.textContent==='检查当前布局'&&!e.disabled)?.click()");
 const layout=await waitFor(()=>evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('检查失败')||t.includes('请重新检查'))"));
 await evaluate("document.querySelector('.branch-preview-shell').scrollIntoView({block:'start'})");await sleep(400);
 await writeFile('/tmp/aspen-branch-unit.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
 console.log(JSON.stringify({status:'PASS',drawing:row.id,unitPositions:record.unit_positions,undoRedo:true,reopened:true,previewProjection:true,formalDrawingUnchanged:true,layout,screenshot:'/tmp/aspen-branch-unit.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
