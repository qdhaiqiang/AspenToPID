// Synthetic PFD: verify stored manual route and its rendered path after reopening.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join,resolve} from 'node:path';
import assert from 'node:assert/strict';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190/').replace(/\/$/,'');
const dir=await mkdtemp(join(tmpdir(),'aspen-pid-signal-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('Timed out waiting for browser state')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;pending.set(n,{done,fail});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
async function api(path){const r=await fetch(origin+path);if(!r.ok)throw Error(`HTTP ${r.status}`);return r.json()}
let child,browser;
try{
 child=spawn(process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
 const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json(),page=await cdp(target.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:1500,height:1050,deviceScaleFactor:1,mobile:false});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 const click=text=>evaluate(`[...document.querySelectorAll('button')].find(e=>e.textContent.trim()===${JSON.stringify(text)}&&!e.disabled)?.click()`);
 const field=async(label,value,scope='document')=>evaluate(`(()=>{const e=[...${scope==='document'?'document':`document.querySelector(${JSON.stringify(scope)})`}.querySelectorAll('label')].find(l=>(l.querySelector('span')?.textContent||l.textContent.trim())===${JSON.stringify(label)})?.querySelector('input,select,textarea');if(!e)throw Error('missing '+${JSON.stringify(label)});const proto=e.tagName==='SELECT'?HTMLSelectElement.prototype:e.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;Object.getOwnPropertyDescriptor(proto,'value').set.call(e,${JSON.stringify(value)});e.dispatchEvent(new Event(e.tagName==='SELECT'?'change':'input',{bubbles:true}))})()`);

 await waitFor(()=>evaluate("document.querySelectorAll('.x6-node[data-cell-id^=\"unit:\"]').length===5"));
 await evaluate("window.confirm=()=>true");
 const doc=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'input[type=file]'});
 await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[resolve('fixtures/synthetic/fine-methanol-water.json')]});
 await waitFor(()=>evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent.includes('首次保存会同时归档源文件'))"));
 await click('展开模型树');
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button.tree-item')].find(b=>b.querySelector('small')?.textContent==='feed')"));
 await evaluate("[...document.querySelectorAll('button.tree-item')].find(b=>b.querySelector('small')?.textContent==='feed').click()");
 await waitFor(()=>evaluate("document.querySelector('#entity-tag')&&!document.querySelector('#entity-tag').disabled"));
 await evaluate("(()=>{const e=document.querySelector('#entity-tag');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,'101');e.dispatchEvent(new Event('input',{bubbles:true}))})()");await click('确认修改');
 await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"stream:feed\"] .x6-edge-label[data-index=\"1\"] rect')"));
 const name=`合成编号框 ${Date.now()}`;await click('图纸版本');await field('图纸名称',name);await click('保存图纸版本');
 const row=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));await click('流程图');
 await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"stream:feed\"] .x6-edge-label[data-index=\"1\"] rect')"));await sleep(2500);
 const measure=()=>evaluate(`(()=>{const edge=document.querySelector('[data-cell-id="stream:feed"]');return {badge:edge.querySelector('.x6-edge-label[data-index="1"]').getAttribute('transform'),name:edge.querySelector('.x6-edge-label[data-index="0"]').getAttribute('transform'),path:edge.querySelector('path[pointer-events="none"]').getAttribute('d')}})()`);
 const before=await measure();await click('编号框沿线前移');await waitFor(async()=>(await measure()).badge!==before.badge);await sleep(1000);const after=await measure();assert.equal(after.name,before.name);assert.equal(after.path,before.path);
 await click('绘图编辑');await click('撤销');await waitFor(async()=>(await measure()).badge===before.badge);await click('重做');await waitFor(async()=>(await measure()).badge===after.badge);
 await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${row.id}`)).version===2);
 const v1=await api(`/api/assets/drawing/${row.id}/versions/1`),v2=await api(`/api/assets/drawing/${row.id}/versions/2`);assert.equal(typeof v2.snapshot.label_offsets['stream:feed'].badge_distance,'number');assert.deepEqual(v2.snapshot.case,v1.snapshot.case);assert.deepEqual(v2.snapshot.routes,v1.snapshot.routes);
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));await click('流程图');
 await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"stream:feed\"] .x6-edge-label[data-index=\"1\"] rect')"));await sleep(2000);const reopened=await measure();assert.deepEqual(reopened,after);
 await click('展开模型树');await waitFor(()=>evaluate("!![...document.querySelectorAll('button.tree-item')].find(b=>b.querySelector('small')?.textContent==='feed')"));await evaluate("[...document.querySelectorAll('button.tree-item')].find(b=>b.querySelector('small')?.textContent==='feed').click()");
 await waitFor(()=>evaluate("[...document.querySelectorAll('button')].some(b=>b.textContent==='编号框恢复自动位置'&&!b.disabled)"));await click('编号框恢复自动位置');
 await waitFor(()=>evaluate("[...document.querySelectorAll('button')].some(b=>b.textContent==='编号框恢复自动位置'&&b.disabled)"));
 await click('绘图编辑');await click('撤销');await waitFor(async()=>(await measure()).badge===after.badge);
 await click('重做');await waitFor(()=>evaluate("[...document.querySelectorAll('button')].some(b=>b.textContent==='重做'&&b.disabled)"));await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${row.id}`)).version===3);
 const v3=await api(`/api/assets/drawing/${row.id}/versions/3`);assert.equal(v3.snapshot.label_offsets['stream:feed'].badge_distance,undefined);assert.deepEqual(v3.snapshot.case,v1.snapshot.case);assert.deepEqual(v3.snapshot.routes,v1.snapshot.routes);
 console.log(JSON.stringify({status:'PASS',drawing:row.id,versions:[1,2,3],badgeBefore:before.badge,badgeAfter:after.badge,nameAndPathPreserved:true,undoRedo:true,reopened:true,resetAutomatic:true}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
