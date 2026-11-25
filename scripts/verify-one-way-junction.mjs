// Synthetic end-to-end check. No real Aspen/AutoCAD or engineering approval is implied.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {resolve,join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190').replace(/\/$/,'');
const dir=await mkdtemp(join(tmpdir(),'aspen-e2e-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('Timed out waiting for browser state')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;const timer=setTimeout(()=>{pending.delete(n);fail(Error(`CDP ${method} timed out`))},15000);pending.set(n,{done:value=>{clearTimeout(timer);done(value)},fail:error=>{clearTimeout(timer);fail(error)}});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);if(!p)return;pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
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
 const fixture=JSON.parse(await readFile(process.env.ASPEN_BACKUP_FIXTURE||'/tmp/aspen-backup-fixture-result.json','utf8'));
 const drawing=await api(`/api/assets/drawing/${fixture.drawing}`);assert.equal(drawing.version,5);
 const source={origin:'manual',source_reference:'合成单向反例'},draftName=`单向连接点反例 ${crypto.randomUUID()}`;
 const draftPayload={page_id:fixture.page,client_draft_id:crypto.randomUUID(),name:draftName,events:[{kind:'apply',operations:[
  {action:'add-junction',junction:{id:'one-way-j',name:'单向连接点',ports:[{id:'in',direction:'in'},{id:'out',direction:'out'}],source}},
  {action:'add-stream',stream:{id:'one-way-feed',name:'单向物流',from:null,to:{junction_id:'one-way-j',port_id:'in'},temperature_k:null,pressure_pa_abs:null,mass_flow_kg_h:0,mass_fractions:null,field_provenance:{name:source,from:source,to:source,mass_flow_kg_h:source}}}]}]};
 assert.equal(drawing.snapshot.case.provenance.origin,'synthetic');
 const created=await fetch(`${origin}/api/drawings/${fixture.drawing}/versions/5/branch-drafts`,{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify(draftPayload)});assert.equal(created.status,201,await created.clone().text());
 await waitFor(()=>evaluate("document.querySelectorAll('.x6-node[data-cell-id^=\"unit:\"]').length===5"));
 await click('图纸版本');await click('刷新图纸列表');
 await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(drawing.name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(drawing.name)}).parentElement.parentElement.querySelector('button').click()`);
 await sleep(200);await click('确认替换');await click('流程图');
 await waitFor(()=>evaluate("document.body.innerText.includes('合成快照重导入验证')"));await sleep(700);await evaluate("[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled)?.click()");
 const pfd=await waitFor(()=>evaluate("[...document.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('未完成布局检查'))"));
 const first=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-one-way-pfd.png',Buffer.from(first.data,'base64'));
 await click('绘图依据');await evaluate("(()=>{const e=[...document.querySelectorAll('summary')].find(x=>x.textContent.trim().startsWith('支路临时预览'));if(e&&!e.parentElement.open)e.click()})()");
 await click('刷新支路草稿列表');await waitFor(()=>evaluate(`document.body.innerText.includes(${JSON.stringify(draftName)})`));
 await evaluate(`(()=>{const li=[...document.querySelectorAll('.branch-preview-panel li')].find(x=>x.innerText.includes(${JSON.stringify(draftName)}));[...li.querySelectorAll('button')].find(b=>b.textContent==='打开草稿').click()})()`);await waitFor(()=>evaluate("document.body.innerText.includes('草稿已恢复') && !!document.querySelector('[data-testid=branch-preview-graph] [data-cell-id=\"junction:one-way-j\"]')"));
 await sleep(700);await evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled)?.click()");
 const branch=await waitFor(()=>evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('未完成布局检查')||t.includes('请重新检查'))"));
 assert.ok(branch.includes('项错误'),branch);
 assert.ok(await evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review button')].some(b=>b.textContent.includes('连接点缺少进入或流出物流'))"));
 await evaluate("[...document.querySelectorAll('.branch-preview-shell .pfd-review button')].find(b=>b.textContent.includes('连接点缺少进入或流出物流')).click()");
 assert.ok(await evaluate("!!document.querySelector('.branch-preview-shell [data-cell-id=\"junction:one-way-j\"].layout-review-highlight')"));
 await evaluate("document.querySelector('.branch-preview-shell').scrollIntoView({block:'start'})");await sleep(300);
 const second=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-one-way-branch.png',Buffer.from(second.data,'base64'));
 assert.equal((await api(`/api/assets/drawing/${fixture.drawing}`)).version,5);
 console.log(JSON.stringify({status:'PASS',drawing:fixture.drawing,version:5,pfd,branch,scenario:"single incoming edge",screenshots:['/tmp/aspen-one-way-pfd.png','/tmp/aspen-one-way-branch.png']}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
