// Synthetic injected future-schema historical snapshot; current production contract still rejects 0.3.
import {spawn} from 'node:child_process';
import {DatabaseSync} from 'node:sqlite';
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
 const row=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>!prior.has(x.id)));
 const before=await api(`/api/assets/drawing/${row.id}/versions/1`);
 const post=body=>({method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify(body)});
 async function postApi(path,body){const r=await fetch(origin+path,post(body));const data=await r.json();if(!r.ok)throw Error(`${r.status}: ${JSON.stringify(data)}`);return data}
 const content=structuredClone(before.snapshot);const sheet=content.drawing_book.sheets[0];
 content.case.streams.find(s=>s.id==='feed').id='current-feed';sheet.snapshot.case.streams.find(s=>s.id==='feed').id='current-feed';
 await postApi(`/api/assets/drawing/${row.id}/versions`,{expected_version:1,snapshot:content,message:'合成替换物流'});
 const historical=structuredClone(before.snapshot),junction={id:'J1',name:'历史合成点',source:{origin:'unknown',source_reference:null},ports:[{id:'OUT',direction:'out'}]};
 historical.case.schema_version='0.3.0';historical.case.junctions=[junction];historical.drawing_book.sheets[0].snapshot.case.schema_version='0.3.0';historical.drawing_book.sheets[0].snapshot.case.junctions=[junction];
 const database=new DatabaseSync(process.env.ASPEN_TEST_DB||'/tmp/aspen-branch-unknown-history-e2e.sqlite');
 try {assert.equal(database.prepare('UPDATE asset_versions SET snapshot_json=? WHERE kind=? AND asset_id=? AND version=?').run(JSON.stringify(historical),'drawing',row.id,1).changes,1)} finally {database.close()}

 const source={origin:'manual',source_reference:'合成依据'};
 const operations=[{action:'add-junction',junction:{id:'j1',name:'合成连接点',source:{origin:'unknown',source_reference:null},ports:[{id:'out',direction:'out'}]}},
 {action:'add-stream',stream:{id:'FEED',name:'合成历史冲突',from:{junction_id:'j1',port_id:'out'},to:null,temperature_k:null,pressure_pa_abs:null,mass_flow_kg_h:null,mass_fractions:null,field_provenance:{name:source,from:source,to:source}}}];
 const saved=await postApi(`/api/drawings/${row.id}/versions/2/branch-drafts`,{page_id:sheet.id,client_draft_id:crypto.randomUUID(),name:'历史冲突草稿',events:[{kind:'apply',operations}]});
 await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)})?.parentElement.textContent.includes('V2')`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);
 await sleep(200);await click('确认替换');await sleep(200);await click('绘图依据');await openSummary('支路临时预览');await click('刷新支路草稿列表');
 await waitFor(()=>evaluate("document.body.innerText.includes('历史冲突草稿')"));await click('检查历史对象 ID');
 await waitFor(()=>evaluate("document.body.innerText.includes('物流 FEED 曾出现于 1 个版本：V1')"));
 await waitFor(()=>evaluate("document.body.innerText.includes('连接点 j1 曾出现于 1 个版本：V1') && document.body.innerText.includes('连接点 j1 的端口 out 曾出现于 1 个版本：V1')"));
 assert.ok(await evaluate("document.body.innerText.includes('已核查新增连接点 1 个、端口 1 个') && document.body.innerText.includes('其他图纸及外部历史仍需检查')"));
 const report=await api(`/api/drawings/${row.id}/branch-drafts/${saved.id}/stream-history`);
 assert.deepEqual(report.matches.map(x=>x.versions),[[1]]);assert.deepEqual(report.junction_matches[0].versions,[1]);assert.deepEqual(report.junction_port_matches[0].versions,[1]);assert.equal(report.junction_history_checked,true);
 historical.case.schema_version='9.0.0';historical.drawing_book.sheets[0].snapshot.case.schema_version='9.0.0';
 const secondDb=new DatabaseSync(process.env.ASPEN_TEST_DB||'/tmp/aspen-branch-unknown-history-e2e.sqlite');
 try {assert.equal(secondDb.prepare('UPDATE asset_versions SET snapshot_json=? WHERE kind=? AND asset_id=? AND version=?').run(JSON.stringify(historical),'drawing',row.id,1).changes,1)} finally {secondDb.close()}
 await click('检查历史对象 ID');await waitFor(()=>evaluate("document.body.innerText.includes('物流身份检查未完成') && document.body.innerText.includes('连接点及端口检查未完成')"));
 const unknown=await api(`/api/drawings/${row.id}/branch-drafts/${saved.id}/stream-history`);assert.equal(unknown.stream_history_checked,false);assert.equal(unknown.junction_history_checked,false);

 await evaluate("[...document.querySelectorAll('.branch-staged h4')].find(e=>e.textContent==='历史对象 ID（只读）').parentElement.scrollIntoView({block:'center'})");await sleep(200);
 const image=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-branch-unknown-history.png',Buffer.from(image.data,'base64'));
 await click('模拟跨页应用');await waitFor(()=>evaluate("document.body.innerText.includes('本图纸历史身份初核发现冲突') && document.body.innerText.includes('历史检查未完成')"));
 const simulation=await api(`/api/drawings/${row.id}/branch-drafts/${saved.id}/application-preview`);
 assert.equal(simulation.history_precheck.status,'conflict');assert.equal(simulation.history_precheck.complete,false);
 assert.equal(simulation.history_precheck.stream_conflict_count,1);assert.equal(simulation.history_precheck.junction_conflict_count,1);assert.equal(simulation.history_precheck.port_conflict_count,1);
 await evaluate("[...document.querySelectorAll('.branch-staged h4')].find(e=>e.textContent==='跨页应用模拟（只读）').parentElement.scrollIntoView({block:'center'})");await sleep(200);
 const simulationImage=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-branch-history-incomplete.png',Buffer.from(simulationImage.data,'base64'));
 const after=await api(`/api/assets/drawing/${row.id}`);assert.equal(after.version,2);assert.deepEqual(after.snapshot,content);
 console.log(JSON.stringify({status:'PASS',drawing:row.id,stream:'FEED',historicalVersions:[1],junctionHistoryChecked:true,fixture:'injected supported and unknown future-schema histories',unknown:'incomplete',savedVersion:2,screenshot:'/tmp/aspen-branch-unknown-history.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
