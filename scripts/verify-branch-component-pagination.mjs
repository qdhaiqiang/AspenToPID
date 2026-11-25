// Synthetic 26-stream branch table pagination and complete CSV export.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm,readdir} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190/').replace(/\/$/,'');
const editComposition=process.env.ASPEN_COMPOSITION_EDIT==='1';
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
 const extra=Array.from({length:23},(_,i)=>({id:`c${String(i+1).padStart(2,'0')}`,name:`合成组分 ${i+1}`,cas:null}));
 seed.case.components.push(...extra);
 seed.drawing_book.sheets.find(s=>s.id===seed.drawing_book.active_id).snapshot.case.components.push(...structuredClone(extra));
 const saved=await fetch(`${origin}/api/assets/drawing/${row.id}/versions`,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({expected_version:1,snapshot:seed,message:'合成组分分页'})});
 assert.equal(saved.status,201,await saved.clone().text());
 const v2=await api(`/api/assets/drawing/${row.id}/versions/2`);
 const source={origin:'manual',source_reference:'合成分页依据'}, fields={name:source,from:source,to:source,mass_flow_kg_h:source,mass_fractions:source};
 const junction={id:'component-j',name:'合成组分连接点',source:{origin:'unknown',source_reference:null},ports:[{id:'in',direction:'in'},{id:'a',direction:'out'},{id:'b',direction:'out'}]};
 const fractions={methanol:0.5,water:0.5};
 const stream=(id,port,to,flow)=>({id,name:id,from:{junction_id:'component-j',port_id:port},to,temperature_k:null,pressure_pa_abs:null,mass_flow_kg_h:flow,mass_fractions:fractions,field_provenance:fields});
 const operations=[{action:'add-junction',junction},{action:'reconnect',stream_id:'feed',side:'to',endpoint:{junction_id:'component-j',port_id:'in'},reason:'合成依据'},
  {action:'add-stream',stream:stream('component-a','a',{unit_id:'column-01',port_id:'feed'},100)},
  {action:'add-stream',stream:stream('component-b','b',null,0)}];
 const save=await fetch(`${origin}/api/drawings/${row.id}/versions/2/branch-drafts`,{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify({page_id:v2.snapshot.drawing_book.active_id,client_draft_id:crypto.randomUUID(),name:'组分分页草稿',events:[{kind:'apply',operations}]})});
 assert.equal(save.status,201,await save.clone().text());const record=await save.json();
 await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);
 await sleep(200);await click('确认替换');await sleep(200);await click('绘图依据');await openSummary('支路临时预览');
 await click('刷新支路草稿列表');await waitFor(()=>evaluate("document.body.innerText.includes('组分分页草稿')"));
 await click('打开草稿');await waitFor(()=>evaluate("document.body.innerText.includes('草稿已恢复')"));
 await click('汇总连接点质量流量');await waitFor(()=>evaluate("document.body.innerText.includes('流量汇总完成')"));
 await openSummary('组分流量明细');await waitFor(()=>evaluate("document.body.innerText.includes('组分流量明细（25 项）') && document.body.innerText.includes('1–20 / 25')"));
 assert.ok(await evaluate("document.body.innerText.includes('甲醇 [methanol]：输入 50 kg/h；输出 50 kg/h；差值 0 kg/h')"));
 assert.ok(await evaluate("document.body.innerText.includes('合成组分 18 [c18]：未完成')"));
 assert.equal(await evaluate("document.body.innerText.includes('合成组分 19 [c19]')"),false);
 await click('下一页组分');await waitFor(()=>evaluate("document.body.innerText.includes('21–25 / 25') && document.body.innerText.includes('合成组分 23 [c23]：未完成')"));
 assert.equal(await evaluate("document.body.innerText.includes('合成组分 18 [c18]')"),false);
 await click('上一页组分');await waitFor(()=>evaluate("document.body.innerText.includes('1–20 / 25')"));
 if(editComposition){
  await openSummary('修改物流组成');await fill('修改物流组成', [['物流','feed'],['组成修改依据','合成组成修订']]);
  await click('载入当前物流组成');await waitFor(()=>evaluate("document.body.innerText.includes('甲醇 [methanol] 质量分数')"));
  await fill('修改物流组成', [['甲醇 [methanol] 质量分数','1e-999']]);await click('将组成修改加入待核对');
  await waitFor(()=>evaluate("document.body.innerText.includes('质量分数须为 0 到 1 的有效数字')"));
  await fill('修改物流组成', [['甲醇 [methanol] 质量分数','0.4'],['组成修改依据','']]);await click('将组成修改加入待核对');
  await waitFor(()=>evaluate("document.body.innerText.includes('载入当前组成并填写修改依据')"));
  await fill('修改物流组成', [['组成修改依据','合成组成修订']]);
  await fill('修改物流组成', [['甲醇 [methanol] 质量分数','0.4'],['水 [water] 质量分数','0.4']]);
  await click('将组成修改加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('已填写的质量分数之和必须为 1')"));
  await fill('修改物流组成', [['水 [water] 质量分数','0.6']]);await click('下一页组成');
  await waitFor(()=>evaluate("document.body.innerText.includes('合成组分 23 [c23] 质量分数')"));
  await fill('修改物流组成', [['合成组分 23 [c23] 质量分数','0']]);await click('上一页组成');
  await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(l=>l.querySelector('span')?.textContent==='甲醇 [methanol] 质量分数')"));
  assert.equal(await evaluate("[...document.querySelectorAll('label')].find(l=>l.querySelector('span')?.textContent==='甲醇 [methanol] 质量分数').querySelector('input').value"),'0.4');
  await evaluate("[...document.querySelectorAll('summary')].find(s=>s.textContent==='修改物流组成').scrollIntoView({block:'start'})");await sleep(200);
  const editorImage=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-composition-editor.png',Buffer.from(editorImage.data,'base64'));
  await click('将组成修改加入待核对');await waitFor(()=>evaluate("document.body.innerText.includes('待核对操作（1/100）')"));
  await openSummary('查看拟定组成和依据');assert.ok(await evaluate("document.body.innerText.includes('合成组成修订') && document.body.innerText.includes('\"c23\": 0')"));
  await click('核对并应用整组预览');await waitFor(()=>evaluate("document.body.innerText.includes('整组变更已加入临时预览')"));
  await waitFor(()=>evaluate("document.body.innerText.includes('物流或其数据已变化，请重新载入后编辑')"));
  assert.equal(await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent==='将组成修改加入待核对').disabled"),true);
  await click('汇总连接点质量流量');await waitFor(()=>evaluate("document.body.innerText.includes('流量汇总完成')"));await openSummary('组分流量明细');
  await waitFor(()=>evaluate("document.body.innerText.includes('甲醇 [methanol]：输入 40 kg/h；输出 50 kg/h；差值 -10 kg/h')"));
  await openSummary('本次预览操作');await openSummary('查看组成前后值');assert.ok(await evaluate("document.body.innerText.includes('修改前') && document.body.innerText.includes('\"methanol\": 0.4')"));
  await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='草稿名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,'组成编辑草稿');e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
  await click('保存支路草稿');await waitFor(()=>evaluate("document.body.innerText.includes('支路草稿已保存')"));
  const list=await api(`/api/drawings/${row.id}/branch-drafts`);const savedItem=list.items.find(x=>x.name==='组成编辑草稿');assert.ok(savedItem);
  const opened=await api(`/api/drawings/${row.id}/branch-drafts/${savedItem.id}`), feed=opened.candidate.streams.find(s=>s.id==='feed');
  assert.deepEqual(feed.mass_fractions,{methanol:0.4,water:0.6,c23:0});assert.equal(feed.field_provenance.mass_fractions.source_reference,'合成组成修订');
  assert.deepEqual(JSON.parse(feed.field_provenance.mass_fractions.original_json),{methanol:0.5,water:0.5});
  const impact=await api(`/api/drawings/${row.id}/branch-drafts/${savedItem.id}/impact`);assert.deepEqual(impact.composition_changed_streams,['feed']);
  await click('刷新支路草稿列表');await waitFor(()=>evaluate("document.body.innerText.includes('组成编辑草稿')"));
  await evaluate(`(()=>{window.confirm=()=>true;const li=[...document.querySelectorAll('.branch-preview-panel > .branch-staged li')].find(x=>x.innerText.includes('组成编辑草稿'));[...li.querySelectorAll('button')].find(b=>b.textContent==='打开草稿').click()})()`);
  await waitFor(()=>evaluate("document.body.innerText.includes('草稿已恢复')"));await click('撤销上一步预览');
  await waitFor(()=>evaluate("document.body.innerText.includes('已重放并撤销保存前的上一步预览')"));await click('汇总连接点质量流量');
  await waitFor(()=>evaluate("document.body.innerText.includes('流量汇总完成')"));await openSummary('组分流量明细');
  await waitFor(()=>evaluate("document.body.innerText.includes('甲醇 [methanol]：输入 50 kg/h；输出 50 kg/h；差值 0 kg/h')"));
  await click('重做上一步预览');await waitFor(()=>evaluate("document.body.innerText.includes('已重做上一步临时预览') || document.body.innerText.includes('已重放并重做上一步预览')"));
  await click('汇总连接点质量流量');await waitFor(()=>evaluate("document.body.innerText.includes('流量汇总完成')"));await openSummary('组分流量明细');
  await waitFor(()=>evaluate("document.body.innerText.includes('甲醇 [methanol]：输入 40 kg/h；输出 50 kg/h；差值 -10 kg/h')"));
 }
 const after=await api(`/api/assets/drawing/${row.id}`);assert.equal(after.version,2);assert.deepEqual(after.snapshot,v2.snapshot);
 await sleep(1200);await evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review button')].find(e=>e.textContent==='检查当前布局'&&!e.disabled)?.click()");
 const review=await waitFor(()=>evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('未完成布局检查')||t.includes('请重新检查'))"));
 await evaluate("document.querySelector('.branch-preview-shell').scrollIntoView({block:'start'})");await sleep(300);
 const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-component-pagination.png',Buffer.from(screenshot.data,'base64'));
 console.log(JSON.stringify({status:'PASS',drawing:row.id,draft:record.id,pages:[20,5],known:'50/50/0 kg/h',missing:'unprovided fractions remain incomplete',version:2,review,screenshot:'/tmp/aspen-component-pagination.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
