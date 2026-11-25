// Synthetic browser round-trip for isolated server-side branch drafts; formal drawing stays unchanged.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190/').replace(/\/$/,'');
const withValues=process.env.ASPEN_FLOW_VALUES==='1';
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
 if(withValues){
  await fill('新增物流', [['质量流量（kg/h，可留空）','1e-999'],['流量依据（填写流量时必填）','合成数据']]);await click('将物流加入待核对');
  await waitFor(()=>evaluate("document.body.innerText.includes('质量流量须为')"));
  await fill('新增物流', [['质量流量（kg/h，可留空）','60'],['流量依据（填写流量时必填）','']]);await click('将物流加入待核对');
  await waitFor(()=>evaluate("document.body.innerText.includes('质量流量须为')"));
  await fill('新增物流', [['流量依据（填写流量时必填）','合成流量 A']]);
  await fill('新增物流', [['温度（K，可留空）','315']]);await click('将物流加入待核对');
  await waitFor(()=>evaluate("document.body.innerText.includes('温度须为有效 K 数值')"));
  await fill('新增物流', [['温度依据（填写温度时必填）','合成温度 A'],['压力依据（填写绝压时必填）','合成压力 A']]);await click('将物流加入待核对');
  await waitFor(()=>evaluate("document.body.innerText.includes('绝压须为有效 Pa 数值')"));
  await fill('新增物流', [['绝压（Pa，可留空）','110000']]);
 }
 await click('将物流加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（3/100）')"));
 if(withValues){await openSummary('查看新增物流及来源');assert.ok(await evaluate("document.body.innerText.includes('\"temperature_k\": 315') && document.body.innerText.includes('合成压力 A')"))}
 if(withValues)assert.deepEqual(await evaluate("['质量流量（kg/h，可留空）','流量依据（填写流量时必填）','温度（K，可留空）','温度依据（填写温度时必填）','绝压（Pa，可留空）','压力依据（填写绝压时必填）'].map(t=>[...document.querySelectorAll('label')].find(l=>l.querySelector('span')?.textContent===t).querySelector('input').value)"),['','','','','','']);
 await fill('新增物流', [['物流 ID','ui-branch-b'],['物流名称','合成支路 B'],['来源','junction|junction-ui|out-b'],['去向','boundary'],['来源依据','合成来源 B']]);
 if(withValues)await fill('新增物流', [['质量流量（kg/h，可留空）','35'],['流量依据（填写流量时必填）','合成流量 B'],['温度（K，可留空）',''],['温度依据（填写温度时必填）',''],['绝压（Pa，可留空）',''],['压力依据（填写绝压时必填）','']]);
 await click('将物流加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（4/100）')"));
 await click('核对并应用整组预览');
 await waitFor(()=>evaluate("document.body.innerText.includes('整组变更已加入临时预览') && !!document.querySelector('[data-testid=branch-preview-graph] [data-cell-id=\"junction:junction-ui\"]')"));
 const result=await evaluate('window.__branchResults.at(-1)');assert.equal(result.valid,true);assert.equal(result.changes.length,4);
 const feed=result.candidate.streams.find(s=>s.id==='feed');assert.deepEqual(feed.to,{junction_id:'junction-ui',port_id:'in'});
 assert.deepEqual(JSON.parse(feed.field_provenance.to.original_json),before.snapshot.case.streams.find(s=>s.id==='feed').to);
 const a=result.candidate.streams.find(s=>s.id==='ui-branch-a');assert.equal(a.mass_flow_kg_h,withValues?60:null);
 if(withValues)assert.deepEqual(a.field_provenance.mass_flow_kg_h,{origin:'manual',source_reference:'合成流量 A'});
 if(withValues){assert.equal(a.temperature_k,315);assert.equal(a.pressure_pa_abs,110000);assert.equal(a.field_provenance.temperature_k.source_reference,'合成温度 A');assert.equal(a.field_provenance.pressure_pa_abs.source_reference,'合成压力 A')}
 if(withValues){const b=result.candidate.streams.find(s=>s.id==='ui-branch-b');assert.equal(b.temperature_k,null);assert.equal(b.pressure_pa_abs,null);assert.equal(b.field_provenance.temperature_k,undefined);assert.equal(b.field_provenance.pressure_pa_abs,undefined)}
 assert.ok(await evaluate("document.body.innerText.includes('1 个连接点 · 11 条物流')"));

 await click('汇总连接点质量流量');
 await waitFor(()=>evaluate("document.body.innerText.includes('流量汇总完成')"));
 const text=await evaluate("[...document.querySelectorAll('.branch-staged')].find(e=>e.querySelector('h4')?.textContent==='连接点质量流量核对').innerText");
 assert.match(text,/合成连接点 \[junction-ui\]/);assert.match(text,/输入：feed/);assert.match(text,/ui-branch-a、ui-branch-b/);
 await openSummary('组分流量明细');
 await waitFor(()=>evaluate("document.body.innerText.includes('甲醇 [methanol]：未完成') && document.body.innerText.includes('水 [water]：未完成')"));
 assert.ok(await evaluate("document.body.innerText.includes('缺少数据：ui-branch-a、ui-branch-b')"));
 if(withValues){assert.match(text,/输入合计 100 kg\/h/);assert.match(text,/输出合计 95 kg\/h/);assert.match(text,/差值 5 kg\/h/)}
 else {assert.match(text,/未填写：ui-branch-a、ui-branch-b/);assert.doesNotMatch(text,/差值 [0-9]/)}
 await openSummary('修改连接点名称');await fill('修改连接点名称', [['连接点','junction-ui'],['新名称','更名连接点'],['修改依据','合成验证']]);
 await click('将名称修改加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（1/100）')"));
 assert.equal(await evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent==='汇总连接点质量流量').disabled"),true);
 await click('核对并应用整组预览');await waitFor(()=>evaluate("window.__branchResults.at(-1)?.candidate?.junctions[0]?.name==='更名连接点'"));
 await waitFor(()=>evaluate("![...document.querySelectorAll('.branch-staged')].find(e=>e.querySelector('h4')?.textContent==='连接点质量流量核对').innerText.includes('合成连接点 [junction-ui]')"));
 await click('撤销上一步预览');await waitFor(()=>evaluate("document.body.innerText.includes('已撤销上一步临时预览')"));
 await waitFor(()=>evaluate("[...document.querySelectorAll('.branch-staged')].find(e=>e.querySelector('h4')?.textContent==='连接点质量流量核对').innerText.includes('合成连接点 [junction-ui]')"));
 if(withValues){
  await openSummary('修改物流质量流量');await fill('修改物流质量流量', [['物流','feed'],['新质量流量（kg/h，留空为待定）','99'],['流量修改依据','合成修订']]);
  await click('将流量修改加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（1/100）')"));
  assert.ok(await evaluate("document.body.innerText.includes('新质量流量 99 kg/h · 依据：合成修订')"));
  await click('核对并应用整组预览');await waitFor(()=>evaluate("window.__branchResults.at(-1)?.candidate?.streams.find(s=>s.id==='feed')?.mass_flow_kg_h===99"));
  await waitFor(()=>evaluate("![...document.querySelectorAll('.branch-staged')].find(e=>e.querySelector('h4')?.textContent==='连接点质量流量核对').innerText.includes('合成连接点 [junction-ui]')"));
  await openSummary('本次预览操作');assert.ok(await evaluate("document.body.innerText.includes('100 kg/h → 99 kg/h · 合成修订')"));
  await click('汇总连接点质量流量');await waitFor(()=>evaluate("[...document.querySelectorAll('.branch-staged')].find(e=>e.querySelector('h4')?.textContent==='连接点质量流量核对').innerText.includes('差值 4 kg/h')"));
  await click('撤销上一步预览');await waitFor(()=>evaluate("document.body.innerText.includes('已撤销上一步临时预览')"));
  await waitFor(()=>evaluate("![...document.querySelectorAll('.branch-staged')].find(e=>e.querySelector('h4')?.textContent==='连接点质量流量核对').innerText.includes('差值 4 kg/h')"));
  await click('重做上一步预览');await waitFor(()=>evaluate("document.body.innerText.includes('已重做上一步临时预览')"));
  await waitFor(()=>evaluate("[...document.querySelectorAll('.branch-staged')].find(e=>e.querySelector('h4')?.textContent==='连接点质量流量核对').innerText.includes('差值 4 kg/h')"));
 }
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='草稿名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,'流量核对草稿');e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存支路草稿');await waitFor(()=>evaluate("document.body.innerText.includes('支路草稿已保存')"));
 const drafts=await api(`/api/drawings/${row.id}/branch-drafts`);assert.equal(drafts.items.length,1);
 const stored=await api(`/api/drawings/${row.id}/branch-drafts/${drafts.items[0].id}`);
 const savedA=stored.candidate.streams.find(s=>s.id==='ui-branch-a');assert.equal(savedA.mass_flow_kg_h,withValues?60:null);
 if(withValues)assert.deepEqual(savedA.field_provenance.mass_flow_kg_h,{origin:'manual',source_reference:'合成流量 A'});
 if(withValues){assert.equal(savedA.temperature_k,315);assert.equal(savedA.pressure_pa_abs,110000);assert.equal(savedA.field_provenance.temperature_k.source_reference,'合成温度 A');assert.equal(savedA.field_provenance.pressure_pa_abs.source_reference,'合成压力 A')}
 if(withValues){
  const revised=stored.candidate.streams.find(s=>s.id==='feed');assert.equal(revised.mass_flow_kg_h,99);
  assert.equal(revised.field_provenance.mass_flow_kg_h.source_reference,'合成修订');
  assert.equal(revised.field_provenance.mass_flow_kg_h.original_value,100);
  assert.equal(stored.changes.at(-1).action,'change-stream-flow');
  const impact=await api(`/api/drawings/${row.id}/branch-drafts/${drafts.items[0].id}/impact`);
  assert.deepEqual(impact.flow_changed_streams,['feed']);
 }
 if(withValues){
  await click('刷新支路草稿列表');await waitFor(()=>evaluate("document.body.innerText.includes('请选择与当前图页和版本一致的草稿')"));
  await click('检查图页影响');await waitFor(()=>evaluate("document.body.innerText.includes('质量流量变更：feed')"));
  await evaluate('window.confirm=()=>true');await click('打开草稿');await waitFor(()=>evaluate("document.body.innerText.includes('草稿已恢复')"));
  await click('汇总连接点质量流量');await waitFor(()=>evaluate("[...document.querySelectorAll('.branch-staged')].find(e=>e.querySelector('h4')?.textContent==='连接点质量流量核对').innerText.includes('差值 4 kg/h')"));
  await click('撤销上一步预览');await waitFor(()=>evaluate("document.body.innerText.includes('已重放并撤销保存前的上一步预览')"));
  await click('汇总连接点质量流量');await waitFor(()=>evaluate("[...document.querySelectorAll('.branch-staged')].find(e=>e.querySelector('h4')?.textContent==='连接点质量流量核对').innerText.includes('差值 5 kg/h')"));
  await click('重做上一步预览');await waitFor(()=>evaluate("document.body.innerText.includes('已重做上一步临时预览') || document.body.innerText.includes('已重放并重做上一步预览')"));
  await click('汇总连接点质量流量');await waitFor(()=>evaluate("[...document.querySelectorAll('.branch-staged')].find(e=>e.querySelector('h4')?.textContent==='连接点质量流量核对').innerText.includes('差值 4 kg/h')"));
 }
 const current=await api(`/api/assets/drawing/${row.id}/versions`);assert.equal(current.items.length,1);
 await sleep(1200);await evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review button')].find(e=>e.textContent==='检查当前布局'&&!e.disabled)?.click()");
 const review=await waitFor(()=>evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('未完成布局检查')||t.includes('请重新检查'))"));
 await evaluate("document.querySelector('.branch-preview-shell').scrollIntoView({block:'start'})");await sleep(300);
 const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-branch-flow-review.png',Buffer.from(screenshot.data,'base64'));
 await evaluate(`(()=>{const original=window.fetch.bind(window);window.fetch=async(...args)=>{const response=await original(...args);if(args[0]==='/api/pfd/branch-candidate-check'&&!window.__heldFlow){window.__heldFlow=true;window.__flowReady=true;await new Promise(r=>window.__releaseFlow=r)}return response}})()`);
 await click('汇总连接点质量流量');await waitFor(()=>evaluate('window.__flowReady===true'));
 await click('图册与图签');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='项目名称')?.querySelector('input')"));
 const projectName=await evaluate("[...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='项目名称').querySelector('input').value");
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='项目名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,'合成并发修改');e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await evaluate('window.__releaseFlow()');await sleep(500);
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='项目名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(projectName)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('绘图依据');await openSummary('支路临时预览');await waitFor(()=>evaluate("document.body.innerText.includes('此预览已失效')"));
 console.log(JSON.stringify({status:'PASS',withValues,flow:text,review,staleResponse:'discarded',screenshot:'/tmp/aspen-branch-flow-review.png',note:'Synthetic draft; flow sums are not engineering balance approval.'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
