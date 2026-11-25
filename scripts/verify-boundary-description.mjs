// Verify imported boundary descriptions, editing, provenance and version reload.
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
 await waitFor(()=>evaluate("!!document.querySelector('input[type=file]')"));
 await evaluate("window.confirm=()=>true");console.log("e2e: importing reference PFD");
 const sourcePath=resolve(process.argv[2]||'');if(!process.argv[2])throw Error('请传入含图外描述的参考 JSON');const source=await readFile(sourcePath),model=JSON.parse(source);
 const doc=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'input[type=file]'});await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[sourcePath]});
 await waitFor(()=>evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent.includes('首次保存会同时归档源文件'))"),60000);await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 const name=`参考图外描述验证 ${Date.now()}`;await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const drawing=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));const v1=await api(`/api/assets/drawing/${drawing.id}/versions/1`),pageId=v1.snapshot.drawing_book.active_id;assert.deepEqual(v1.snapshot.case,model);
 await click('流程图');await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"boundary:in:S-101\"]')"),60000);
 const text=()=>evaluate("document.querySelector('[data-cell-id=\"boundary:in:S-101\"]')?.textContent");await waitFor(async()=>{const t=await text();return t?.includes('上游配料工序')&&t.includes('ISBL')&&t.includes('混合二醇粗料')},60000);
 await click('展开模型树');await waitFor(()=>evaluate("!![...document.querySelectorAll('.model-browser button.tree-item')].find(e=>e.querySelector('small')?.textContent==='S-101')"));
 await evaluate("[...document.querySelectorAll('.model-browser button.tree-item')].find(e=>e.querySelector('small')?.textContent==='S-101').click()");
 await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.includes('来源或去向'))?.querySelector('input')"));
 await evaluate("(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.includes('来源或去向')).querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,'测试上游工序');e.dispatchEvent(new Event('input',{bubbles:true}))})()");
 await click('应用图外描述');await waitFor(()=>evaluate("document.body.innerText.includes('图外描述已更新')"));await waitFor(async()=>(await text())?.includes('测试上游工序'),60000);
 await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===2,60000);
 const v2=await api(`/api/assets/drawing/${drawing.id}/versions/2`),changed=v2.snapshot.case.streams.find(x=>x.id==='S-101');assert.equal(changed.boundary.location,'测试上游工序');assert.equal(changed.boundary.area,'ISBL');assert.equal(changed.field_provenance.boundary.origin,'manual');assert.ok(changed.field_provenance.boundary.original_json.includes('上游配料工序'));
 const archived=await fetch(`${origin}/api/drawings/${drawing.id}/versions/2/input-sources/${pageId}/file`);assert.equal(archived.status,200);assert.deepEqual(Buffer.from(await archived.arrayBuffer()),source);
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));await click('流程图');
 await waitFor(async()=>(await text())?.includes('测试上游工序'),60000);console.log(JSON.stringify({status:'PASS',drawing:drawing.id,versions:[1,2],initial:'上游配料工序 / ISBL',updated:'测试上游工序 / ISBL',sourceBytesPreserved:true,originalValuePreserved:true}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
