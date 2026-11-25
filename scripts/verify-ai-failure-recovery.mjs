// Remote model browser integration with synthetic data only.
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

 await page.send('Page.enable');await page.send('Page.addScriptToEvaluateOnNewDocument',{source:`(()=>{const original=window.fetch.bind(window);window.__attempts=0;window.fetch=(input,options)=>{const path=String(input);if(path==='/api/ai/status')return Promise.resolve(new Response(JSON.stringify({enabled:true,host:'synthetic.local',proposal_validation_version:3}),{status:200,headers:{'content-type':'application/json'}}));if(path==='/api/ai/proposal'){window.__attempts++;return new Promise(resolve=>{window.__failAI=()=>resolve(new Response(JSON.stringify({error:{message:'合成服务连接失败'}}),{status:503,headers:{'content-type':'application/json'}}))})}return original(input,options)}})();`});
 await page.send('Page.reload');await waitFor(()=>evaluate("window.__attempts===0 && !!document.querySelector('[data-cell-id=\"unit:column-01\"]')"));
 const transform=()=>evaluate("document.querySelector('[data-cell-id=\"unit:column-01\"]').getAttribute('transform')");const before=await transform();
 await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.includes('AI 自然语言改图')).click()");await waitFor(()=>evaluate("!!document.querySelector('#proposal-command') && document.querySelector('.chat-subtitle')?.textContent.includes('synthetic.local')"));
 const command='把设备 column-01 向右移动 50';
 const setText=value=>evaluate(`(()=>{const e=document.querySelector('#proposal-command');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(e,${JSON.stringify(value)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 const value=()=>evaluate("document.querySelector('#proposal-command').value");
 await setText(command);await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='发送给模型'&&!b.disabled)"));await click('发送给模型');
 await waitFor(()=>evaluate("window.__attempts===1 && typeof window.__failAI==='function'"));await waitFor(async()=>await value()==='');await evaluate('window.__failAI()');
 await waitFor(async()=>await value()===command);assert.ok(await evaluate("document.querySelector('.chat-history').innerText.includes('合成服务连接失败')"));assert.equal(await transform(),before);
 await writeFile('/tmp/aspen-ai-failure-retry.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
 await click('发送给模型');await waitFor(()=>evaluate('window.__attempts===2'));await waitFor(async()=>await value()==='');await setText('用户正在编辑的新指令');await waitFor(async()=>await value()==='用户正在编辑的新指令');await evaluate('window.__failAI()');
 await waitFor(()=>evaluate("[...document.querySelectorAll('.chat-history .chat-assistant')].filter(x=>x.innerText.includes('合成服务连接失败')).length===2"));assert.equal(await value(),'用户正在编辑的新指令');assert.equal(await transform(),before);
 await setText('把设备 column-01 向右移动');await sleep(100);await click('本地生成提案');await waitFor(()=>evaluate("document.querySelector('.chat-history').innerText.includes('本地规则支持')"));assert.equal(await value(),'把设备 column-01 向右移动');assert.equal(await transform(),before);
 await setText(command);await sleep(100);await click('本地生成提案');await waitFor(()=>evaluate("!!document.querySelector('.proposal-ghost') && !![...document.querySelectorAll('button')].find(b=>b.textContent==='确认应用到草稿')"));assert.equal(await transform(),before);await click('放弃提案');
 await writeFile('/tmp/aspen-ai-failure-recovery.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
 console.log(JSON.stringify({status:'PASS',requests:'synthetic intercepted failures',retryTextRestored:true,newInputPreserved:true,invalidLocalInputPreserved:true,localFallbackPreview:true,diagramUnchanged:true}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
