// Synthetic browser race test; run only on an isolated test service.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190').replace(/\/$/,'');
const failHistory=process.env.ASPEN_HISTORY_ERROR==='1';
const switchHistory=process.env.ASPEN_HISTORY_SWITCH==='1';
assert.ok(!(failHistory&&switchHistory));
const dir=await mkdtemp(join(tmpdir(),'aspen-history-race-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('timeout')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;pending.set(n,{done,fail});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
async function api(path){const r=await fetch(origin+path);if(!r.ok)throw Error(`HTTP ${r.status}: ${await r.text()}`);return r.json()}
async function post(path,body){const r=await fetch(origin+path,{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify(body)});if(!r.ok)throw Error(`HTTP ${r.status}: ${await r.text()}`);return r.json()}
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
 await evaluate(`(()=>{const original=window.fetch.bind(window);window.fetch=async(...args)=>{const response=await original(...args),url=String(args[0]),method=args[1]?.method||'GET',versions=url.startsWith('/api/assets/drawing/')&&url.endsWith('/versions');if(method==='GET'&&versions&&!window.__heldHistory){window.__heldHistory=true;await new Promise(resolve=>window.__releaseHistory=resolve);if(${failHistory})return new Response(JSON.stringify({error:{message:'合成历史请求失败'}}),{status:503,headers:{'content-type':'application/json'}})}if(${failHistory}&&method==='POST'&&versions){window.__heldSave=true;await new Promise(resolve=>window.__releaseSave=resolve)}return response}})()`);
 await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 const name=`版本历史并发 ${crypto.randomUUID()}`;
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const drawing=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));await waitFor(()=>evaluate('window.__heldHistory===true'));
 await click('流程图');await evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.includes('AI 自然语言改图')).click()");await waitFor(()=>evaluate("!!document.querySelector('#proposal-command')"));
 await evaluate("(()=>{const e=document.querySelector('#proposal-command');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(e,'把设备 T-101 名称改为 历史并发测试塔');e.dispatchEvent(new Event('input',{bubbles:true}))})()");
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='本地生成提案'&&!b.disabled)"));await click('本地生成提案');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='确认应用到草稿')"));await click('确认应用到草稿');
 await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('变更已应用到草稿')"));await click('保存图纸版本');
 await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===2);
 if(failHistory){
  await waitFor(()=>evaluate('window.__heldSave===true'));await evaluate('window.__releaseHistory()');await sleep(700);
  assert.ok(await evaluate("[...document.querySelectorAll('button')].filter(b=>b.textContent.trim()==='保存图纸版本').every(b=>b.disabled)"),'旧历史错误解除正在进行的保存锁');
  await evaluate('window.__releaseSave()');await waitFor(()=>evaluate("[...document.querySelectorAll('button')].some(b=>b.textContent.trim()==='保存图纸版本'&&!b.disabled)"));
 }else{
  await click('图纸版本');await waitFor(()=>evaluate("document.body.innerText.includes('当前 V2 / 最新 V2')"));
  await waitFor(()=>evaluate("[...document.querySelectorAll('.version-row')].some(e=>e.textContent.includes('V2 ·'))"));
  await evaluate('window.__releaseHistory()');await sleep(700);
  assert.ok(await evaluate("document.body.innerText.includes('当前 V2 / 最新 V2')"),'旧历史响应覆盖了最新版本号');
  assert.ok(await evaluate("[...document.querySelectorAll('.version-row')].some(e=>e.textContent.includes('V2 ·'))"),'旧历史响应覆盖了新版本列表');
 }
 if(switchHistory){
  const first=await api(`/api/assets/drawing/${drawing.id}/versions/1`),nameB=`版本历史切换 ${crypto.randomUUID()}`;
  const b=await post('/api/assets/drawing',{name:nameB,snapshot:first.snapshot});await click('刷新图纸列表');
  await waitFor(()=>evaluate(`!![...document.querySelectorAll('.version-row')].find(e=>e.textContent.includes(${JSON.stringify(nameB)}))`));
  await evaluate(`(()=>{const original=window.fetch.bind(window);window.fetch=async(...args)=>{const r=await original(...args);if(args[0]===${JSON.stringify('/api/assets/drawing/'+b.id+'/versions')}){window.__heldOther=true;await new Promise(resolve=>window.__releaseOther=resolve)}return r}})()`);
  await evaluate(`[...document.querySelectorAll('.version-row')].find(e=>e.textContent.includes(${JSON.stringify(nameB)})).querySelector('button').click()`);
  await waitFor(()=>evaluate('window.__heldOther===true'));await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent.includes(${JSON.stringify(nameB)})`));
  assert.ok(await evaluate("![...document.querySelectorAll('.version-row')].some(e=>e.textContent.includes('V2 ·'))"),'新图纸加载期间仍展示旧图纸的版本历史');
  await evaluate('window.__releaseOther()');await waitFor(()=>evaluate("[...document.querySelectorAll('.version-row')].some(e=>e.textContent.includes('V1 ·'))"));
  assert.equal((await api(`/api/assets/drawing/${b.id}`)).version,1);
 }
 assert.equal((await api(`/api/assets/drawing/${drawing.id}`)).version,2);
 console.log(JSON.stringify({status:'PASS',drawing:drawing.id,scenario:failHistory?'old history failure cannot unlock pending save':switchHistory?'old history cannot replace newer history or leak across drawings':'old response cannot replace newer history'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
