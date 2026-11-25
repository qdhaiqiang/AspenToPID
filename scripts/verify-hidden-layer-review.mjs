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
 await waitFor(()=>evaluate("document.querySelectorAll('.x6-node[data-cell-id^=\"unit:\"]').length===5"));
 await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 const name=`合成隐藏图层 ${crypto.randomUUID()}`;await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const drawing=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));const before=await api(`/api/assets/drawing/${drawing.id}/versions/1`);
 await click('流程图');await sleep(700);
 async function check(){await evaluate("[...document.querySelectorAll('.pfd-review button')].find(x=>x.textContent==='检查当前布局'&&!x.disabled)?.click()");return waitFor(()=>evaluate("[...document.querySelectorAll('.pfd-review [role=status]')].map(x=>x.textContent).find(t=>t.includes('检查完成')||t.includes('未完成布局检查')||t.includes('请重新检查'))"))}
 const initial=await check();assert.ok(initial.includes('检查完成'),initial);
 await evaluate("(()=>{const s=[...document.querySelectorAll('summary')].find(x=>x.textContent==='图层显示 / 画布锁定');if(!s.parentElement.open)s.click();const row=[...document.querySelectorAll('.layer-row')].find(x=>x.querySelector('span')?.textContent==='物流');row.querySelector('input[type=checkbox]').click()})()");
 await waitFor(()=>evaluate("[...document.querySelectorAll('.pfd-review [role=status]')].some(x=>x.textContent.includes('请重新检查'))"));
 const hidden=await check();assert.ok(hidden.includes('存在隐藏图元'),hidden);assert.equal(await evaluate("document.querySelector('.pfd-review summary').textContent"),'检查结果');
 const hiddenShot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-hidden-layer-block.png',Buffer.from(hiddenShot.data,'base64'));
 await evaluate("[...document.querySelectorAll('.layer-row')].find(x=>x.querySelector('span')?.textContent==='物流').querySelector('input[type=checkbox]').click()");await sleep(500);
 const restored=await check();assert.ok(restored.includes('检查完成'),restored);
 assert.ok(await evaluate("document.querySelector('.pfd-review .review-scope')?.textContent.includes('自由线条检查自身及与对象')"));
 assert.equal((await api(`/api/assets/drawing/${drawing.id}`)).version,1);assert.deepEqual((await api(`/api/assets/drawing/${drawing.id}/versions/1`)).snapshot,before.snapshot);
 const shot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-hidden-layer-restored.png',Buffer.from(shot.data,'base64'));
 console.log(JSON.stringify({status:'PASS',drawing:drawing.id,hidden:'check blocked',restored,version:1,screenshots:['/tmp/aspen-hidden-layer-block.png','/tmp/aspen-hidden-layer-restored.png']}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
