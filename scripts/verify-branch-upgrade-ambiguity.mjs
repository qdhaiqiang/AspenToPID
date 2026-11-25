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
 const fixture=JSON.parse(await readFile('fixtures/synthetic/fine-methanol-water.json','utf8'));
 fixture.components.push({...fixture.components[0],id:fixture.components[0].id.toUpperCase()});
 const path=join(dir,'ambiguous.json');await writeFile(path,JSON.stringify(fixture));await evaluate('window.confirm=()=>true');
 const doc=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'input[type=file]'});
 await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[path]});
 await waitFor(()=>evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent.includes('首次保存会同时归档源文件'))"));
 const name=`合成升级检查 ${crypto.randomUUID()}`;
 await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const row=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 const before=await api(`/api/assets/drawing/${row.id}/versions/1`);
 await click('绘图依据');await openSummary('支路临时预览');
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='检查已保存图页的升级影响'&&!e.disabled)"));
 await click('检查已保存图页的升级影响');
 await waitFor(()=>evaluate("document.querySelector('.branch-preview-panel .branch-staged').innerText.includes('身份歧义存在，需处理')"));
 const report=await evaluate("document.querySelector('.branch-preview-panel .branch-staged').innerText");
 assert.ok(report.includes('组分') && report.includes('methanol') && report.includes('METHANOL'),report);
 await click('检查已保存图册的升级影响');
 const bookPanel="[...document.querySelectorAll('.branch-preview-panel > .branch-staged')].find(e=>e.querySelector('h4')?.textContent==='已保存图册的支路升级影响')";
 await waitFor(()=>evaluate(`${bookPanel}?.innerText.includes('身份歧义存在，需处理')`));
 const bookText=await evaluate(`${bookPanel}.innerText`);assert.ok(bookText.includes('组分')&&bookText.includes('methanol')&&bookText.includes('METHANOL'),bookText);
 const bookReport=await api(`/api/drawings/${row.id}/versions/1/branch-book-upgrade-preview`);assert.equal(bookReport.pages.length,1);assert.equal(bookReport.pages[0].report.identity_ambiguous,true);
 assert.deepEqual((await api(`/api/assets/drawing/${row.id}/versions/1`)).snapshot,before.snapshot);assert.equal((await api(`/api/assets/drawing/${row.id}`)).version,1);
 await evaluate("document.querySelector('.branch-preview-panel .branch-staged').scrollIntoView({block:'start'})");await sleep(300);
 const image=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-branch-upgrade-ambiguity.png',Buffer.from(image.data,'base64'));
 await click('流程图');await sleep(700);await evaluate("[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled)?.click()");
 const layout=await waitFor(()=>evaluate("[...document.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('未完成布局检查'))"));
 const graph=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-branch-upgrade-ambiguity-pfd.png',Buffer.from(graph.data,'base64'));
 console.log(JSON.stringify({status:'PASS',drawing:row.id,identityAmbiguity:['methanol','METHANOL'],version:1,layout,screenshot:'/tmp/aspen-branch-upgrade-ambiguity.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
