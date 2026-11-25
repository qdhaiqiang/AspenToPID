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
 const name=`合成升级检查 ${crypto.randomUUID()}`;
 await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');
 const row=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 const before=await api(`/api/assets/drawing/${row.id}/versions/1`);
 await click('绘图依据');await openSummary('支路临时预览');
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='从已保存图页创建临时预览'&&!e.disabled)"));
 await click('检查已保存图页的升级影响');
 await waitFor(()=>evaluate("document.querySelector('.branch-preview-panel')?.innerText.includes('0.2.0 → 0.3.0') || document.querySelector('.branch-preview-panel')?.innerText.includes('0.1.0 → 0.3.0')"));
 const report=await evaluate("document.querySelector('.branch-preview-panel .branch-staged').innerText");
 assert.ok(report.includes('新增连接点 0') && report.includes('推断连接 0') && report.includes('尚不可用于正式保存'),report);
 await evaluate(`(()=>{const original=window.fetch.bind(window);window.fetch=async(...args)=>{const response=await original(...args);if(String(args[0]).includes('/branch-upgrade-preview')&&!window.__heldOnce){window.__heldOnce=true;window.__heldReady=true;await new Promise(r=>window.__releaseUpgrade=r)}return response}})()`);
 await click('检查已保存图页的升级影响');await waitFor(()=>evaluate('window.__heldReady===true'));
 await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${row.id}`)).version===2);
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='检查已保存图页的升级影响'&&!e.disabled)"));
 assert.ok(!(await evaluate("document.querySelector('.branch-preview-panel .branch-staged').innerText")).includes('已保存 V1'));
 await evaluate('window.__releaseUpgrade()');await sleep(500);
 assert.ok(!(await evaluate("document.querySelector('.branch-preview-panel .branch-staged').innerText")).includes('已保存 V1'));
 await click('检查已保存图页的升级影响');await waitFor(()=>evaluate("document.querySelector('.branch-preview-panel .branch-staged').innerText.includes('已保存 V2')"));
 await evaluate('window.__heldOnce=false;window.__heldReady=false');
 await click('检查已保存图页的升级影响');await waitFor(()=>evaluate('window.__heldReady===true'));
 await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${row.id}`)).version===3);
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='检查已保存图页的升级影响'&&!e.disabled)"));
 await click('检查已保存图页的升级影响');await waitFor(()=>evaluate("document.querySelector('.branch-preview-panel .branch-staged').innerText.includes('已保存 V3')"));
 await evaluate('window.__releaseUpgrade()');await sleep(500);
 assert.ok(await evaluate("document.querySelector('.branch-preview-panel .branch-staged').innerText.includes('已保存 V3')"));
 assert.deepEqual((await api(`/api/assets/drawing/${row.id}/versions/1`)).snapshot,before.snapshot);
 const after=await api(`/api/assets/drawing/${row.id}`);assert.equal(after.version,3);
 await evaluate("document.querySelector('.branch-preview-panel .branch-staged').scrollIntoView({block:'start'})");await sleep(300);
 const image=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-branch-upgrade-report.png',Buffer.from(image.data,'base64'));
 console.log(JSON.stringify({status:'PASS',drawing:row.id,versions:[1,2,3],noInferredConnections:true,staleResponse:'ignored',screenshot:'/tmp/aspen-branch-upgrade-report.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
