// Synthetic combined junction position, route, label persistence and undo.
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
 await evaluate("document.querySelector('.branch-preview-shell').scrollIntoView({block:'center'})");await sleep(500);
 const junction='[data-testid=branch-preview-graph] [data-cell-id="junction:junction-ui"]';
 const junctionTransform=()=>evaluate(`document.querySelector(${JSON.stringify(junction)})?.getAttribute('transform')`);
 const startPosition=await junctionTransform();
 const circle=await evaluate(`(()=>{const r=document.querySelector(${JSON.stringify(junction)}).querySelector('circle').getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height/2}})()`);
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:circle.x,y:circle.y});await page.send('Input.dispatchMouseEvent',{type:'mousePressed',x:circle.x,y:circle.y,button:'left',buttons:1,clickCount:1});
 for(let i=1;i<=8;i++)await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:circle.x+35*i/8,y:circle.y-25*i/8,button:'left',buttons:1});
 await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:circle.x+35,y:circle.y-25,button:'left',buttons:0,clickCount:1});
 await waitFor(()=>evaluate("document.body.innerText.includes('连接点位置已更新')"));const movedPosition=await waitFor(async()=>{const x=await junctionTransform();return x&&x!==startPosition&&x});
 const edge='[data-testid=branch-preview-graph] [data-cell-id="stream:overhead"]';
 const point=await evaluate(`(()=>{const owner=document.querySelector(${JSON.stringify(edge)}),p=owner.querySelector('path[stroke="transparent"]');for(let i=1;i<20;i++){let q=p.getPointAtLength(p.getTotalLength()*i/20).matrixTransform(p.getScreenCTM()),hit=document.elementFromPoint(q.x,q.y);if(hit?.closest('[data-cell-id]')===owner)return {x:q.x,y:q.y}}throw Error('no clickable edge point')})()`);
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:point.x,y:point.y});await page.send('Input.dispatchMouseEvent',{type:'mousePressed',x:point.x,y:point.y,button:'left',buttons:1,clickCount:1});await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:point.x,y:point.y,button:'left',buttons:0,clickCount:1});
 await waitFor(()=>evaluate("!!document.querySelector('.x6-edge-tool-vertex-path')"));
 const tool=await evaluate(`(()=>{const p=document.querySelector('.x6-edge-tool-vertex-path');for(let i=1;i<20;i++){let q=p.getPointAtLength(p.getTotalLength()*i/20).matrixTransform(p.getScreenCTM()),hit=document.elementFromPoint(q.x,q.y);if(hit===p)return {x:q.x,y:q.y}}throw Error('no clickable vertex tool point')})()`);
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:tool.x,y:tool.y});await page.send('Input.dispatchMouseEvent',{type:'mousePressed',x:tool.x,y:tool.y,button:'left',buttons:1,clickCount:1});
 for(let i=1;i<=8;i++)await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:tool.x+45*i/8,y:tool.y+35*i/8,button:'left',buttons:1});
 await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:tool.x+45,y:tool.y+35,button:'left',buttons:0,clickCount:1});
 await waitFor(()=>evaluate("document.body.innerText.includes('物流折点已更新')"));
 await openSummary('调整物流标注');await fill('调整物流标注', [['物流','overhead'],['沿线位置（0 到 1）','0.4'],['法向偏移（-1000 到 1000）','70']]);
 await click('调整标注位置');await waitFor(()=>evaluate("document.body.innerText.includes('物流标注位置已更新')"));
 const label='[data-testid=branch-preview-graph] [data-cell-id="stream:overhead"] .x6-edge-label';
 const labelTransform=()=>evaluate(`document.querySelector(${JSON.stringify(label)})?.getAttribute('transform')`);await sleep(500);const movedLabel=await labelTransform();
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='草稿名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,'折点草稿');e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存支路草稿');await waitFor(()=>evaluate("document.body.innerText.includes('支路草稿已保存')"));
 let list=await api(`/api/drawings/${row.id}/branch-drafts`);assert.equal(list.items.length,1);
 let record=await api(`/api/drawings/${row.id}/branch-drafts/${list.items[0].id}`);assert.ok(record.route_overrides.overhead?.length>0);assert.equal(record.events.at(-1).kind,'set-label');assert.ok(record.junction_positions['junction-ui']);assert.deepEqual(record.label_overrides.overhead,{distance:0.4,offset:70});
 await sleep(1000);const routePath=await evaluate(`document.querySelector(${JSON.stringify(edge)}).querySelector('path[stroke="transparent"]').getAttribute('d')`);
 await evaluate('location.reload()');await waitFor(()=>evaluate("document.querySelectorAll('.x6-node[data-cell-id^=\"unit:\"]').length===5"));await click('图纸版本');await click('刷新图纸列表');
 await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);
 await sleep(200);await click('确认替换');await sleep(200);await click('绘图依据');await openSummary('支路临时预览');await click('刷新支路草稿列表');
 await waitFor(()=>evaluate("document.body.innerText.includes('折点草稿')"));await click('打开草稿');await waitFor(()=>evaluate("document.body.innerText.includes('草稿已恢复')"));
 await waitFor(()=>evaluate(`document.querySelector(${JSON.stringify(edge)})?.querySelector('path[stroke="transparent"]')?.getAttribute('d')===${JSON.stringify(routePath)}`));
 await waitFor(async()=>(await junctionTransform())===movedPosition && (await labelTransform())===movedLabel);
 await sleep(1200);let layout='';
 for(let i=0;i<4;i++){
  await evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review button')].find(e=>e.textContent==='检查当前布局'&&!e.disabled)?.click()");
  layout=await waitFor(()=>evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('请重新检查')||t.includes('检查失败'))"));
  if(layout.includes('检查完成'))break;await sleep(1400);
 }
 assert.ok(layout.includes('检查完成'),layout);
 await evaluate("document.querySelector('.branch-preview-shell').scrollIntoView({block:'center'})");await sleep(300);
 const image=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-branch-mixed-restored.png',Buffer.from(image.data,'base64'));
 await click('撤销上一步预览');await waitFor(async()=>{const x=await labelTransform();return x&&x!==movedLabel});
 await click('撤销上一步预览');await waitFor(()=>evaluate(`document.querySelector(${JSON.stringify(edge)})?.querySelector('path[stroke="transparent"]')?.getAttribute('d')!==${JSON.stringify(routePath)}`));
 await click('撤销上一步预览');await waitFor(async()=>(await junctionTransform())===startPosition);
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='草稿名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,'折点撤销');e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存支路草稿');await waitFor(()=>evaluate("document.body.innerText.includes('支路草稿已保存')"));
 list=await api(`/api/drawings/${row.id}/branch-drafts`);record=await api(`/api/drawings/${row.id}/branch-drafts/${list.items.find(x=>x.name==='折点撤销').id}`);assert.deepEqual(record.route_overrides,{});assert.deepEqual(record.label_overrides,{});assert.deepEqual(record.junction_positions,{});
 const after=await api(`/api/assets/drawing/${row.id}`);assert.equal(after.version,1);assert.deepEqual(after.snapshot,before.snapshot);
 console.log(JSON.stringify({status:'PASS',drawing:row.id,stream:'overhead',changes:'position, route and label saved and reloaded',undo:'all restored',layout,version:1,screenshot:'/tmp/aspen-branch-mixed-restored.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
