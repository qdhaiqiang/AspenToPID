// End-to-end synthetic branch preview. It creates only a normal legacy V1; branch candidates remain transient.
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
 await click('保存图纸版本');
 const row=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>!prior.has(x.id)));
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
 await sleep(1500);let layout='';
 for(let i=0;i<4;i++){
  await evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review button')].find(e=>e.textContent==='检查当前布局'&&!e.disabled)?.click()");layout=await waitFor(()=>evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('请重新检查')||t.includes('检查失败'))"));
  if(layout.includes('检查完成'))break;await sleep(1400);
 }
 assert.ok(layout.includes('检查完成'),layout);
 const routing=await evaluate("document.querySelector('.branch-preview-shell .route-warning')?.textContent || ''");
 await evaluate("document.querySelector('.branch-preview-shell').scrollIntoView({block:'start'})");await sleep(300);
 const visibility=await evaluate("(()=>{let el=document.querySelector('[data-testid=branch-preview-graph]'),c=el.getBoundingClientRect(),p=document.querySelector('.branch-preview-shell .pfd-review').getBoundingClientRect(),shell=el.parentElement;return {canvas:{left:c.left,right:c.right,style:el.getAttribute('style'),computed:getComputedStyle(el).gridColumn},shell:{display:getComputedStyle(shell).display,columns:getComputedStyle(shell).gridTemplateColumns,children:[...shell.children].map(x=>x.className)},panel:{left:p.left,right:p.right},nodes:[...document.querySelectorAll('[data-testid=branch-preview-graph] .x6-node')].map(e=>{let r=e.getBoundingClientRect();return {id:e.getAttribute('data-cell-id'),inside:r.left>=c.left-2&&r.right<=c.right+2&&r.top>=c.top-2&&r.bottom<=c.bottom+2}})}})()");
 assert.ok(visibility.nodes.every(n=>n.inside));
 assert.ok(visibility.canvas.right<=visibility.panel.left+2,JSON.stringify(visibility));
 const image=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-branch-editor-preview.png',Buffer.from(image.data,'base64'));
 await openSummary('增删连接点端口');
 await fill('增删连接点端口', [['连接点','junction-ui'],['端口 ID','extra'],['新增或修改后的方向','out'],['修改依据','合成端口依据']]);
 await click('将新增端口加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（1/100）')"));
 await click('核对并应用整组预览');
 await waitFor(()=>evaluate("window.__branchResults.at(-1)?.candidate?.junctions[0]?.ports.some(p=>p.id==='extra')"));
 await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（0/100）') && !![...document.querySelectorAll('button')].find(e=>e.textContent==='将删除端口加入待核对'&&!e.disabled)"));
 await click('将删除端口加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（1/100）')"));
 await click('核对并应用整组预览');
 await waitFor(()=>evaluate("window.__branchResults.at(-1)?.valid && !window.__branchResults.at(-1).candidate.junctions[0].ports.some(p=>p.id==='extra')"));
 await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（0/100）') && !![...document.querySelectorAll('button')].find(e=>e.textContent==='将新增端口加入待核对'&&!e.disabled)"));
 await click('将新增端口加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('该 ID 在本次临时预览中已使用')"));
 await click('撤销上一步预览');await waitFor(()=>evaluate("document.body.innerText.includes('本次预览操作（5）')"));
 await click('撤销上一步预览');await waitFor(()=>evaluate("document.body.innerText.includes('本次预览操作（4）')"));
 await fill('新增物流', [['物流 ID','ui-occupied'],['物流名称','合成占用反例'],['来源','junction|junction-ui|out-a'],['去向','boundary'],['来源依据','合成反例']]);
 await click('将物流加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（1/100）')"));
 await click('核对并应用整组预览');
 await waitFor(()=>evaluate("document.body.innerText.includes('所选变更未通过检查') && document.body.innerText.includes('端口已被多条物流占用')"));
 assert.equal((await evaluate('window.__branchResults.at(-1)')).valid,false);
 assert.ok(await evaluate("document.body.innerText.includes('1 个连接点 · 11 条物流')"));
 await evaluate("document.querySelector('.branch-staged li button').click()");
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='撤销上一步预览'&&!e.disabled)"));
 await click('撤销上一步预览');await waitFor(()=>evaluate("document.body.innerText.includes('0 个连接点 · 9 条物流')"));
 await click('将连接点加入待核对');
 await waitFor(()=>evaluate("document.body.innerText.includes('该 ID 在本次临时预览中已使用')"));
 assert.ok(await evaluate("document.body.innerText.includes('待核对操作（0/100）')"));
 await fill('新增连接点', [['连接点 ID','junction-race']]);
 await click('将连接点加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（1/100）')"));
 await evaluate(`(()=>{const original=window.fetch.bind(window);window.fetch=async(...args)=>{const response=await original(...args);if(args[0]==='/api/pfd/branch-edit-preview'&&!window.__heldOnce){window.__heldOnce=true;window.__heldReady=true;await new Promise(r=>window.__releaseBranch=r)}return response}})()`);
 await click('核对并应用整组预览');await waitFor(()=>evaluate('window.__heldReady===true'));
 await click('图册与图签');
 await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='项目名称')?.querySelector('input')"));
 const projectName=await evaluate("[...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='项目名称').querySelector('input').value");
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='项目名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,'合成并发修改');e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await evaluate('window.__releaseBranch()');await sleep(500);
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='项目名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(projectName)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('绘图依据');await openSummary('支路临时预览');
 await waitFor(()=>evaluate("document.body.innerText.includes('此预览已失效') && !![...document.querySelectorAll('button')].find(e=>e.textContent==='从已保存图页创建临时预览'&&!e.disabled)"));
 await click('从已保存图页创建临时预览');await waitFor(()=>evaluate("document.body.innerText.includes('已创建临时预览')"));
 const after=await api(`/api/assets/drawing/${row.id}`);assert.equal(after.version,1);assert.deepEqual(after.snapshot,before.snapshot);
 console.log(JSON.stringify({status:'PASS',drawing:row.id,staged:4,rejected:'PORT_OCCUPIED',staleResponse:'discarded',savedVersion:after.version,layout,routing,visibility,screenshot:'/tmp/aspen-branch-editor-preview.png',note:'temporary preview only; no engineering approval'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
