// Synthetic browser verification of the local natural-language route proposal.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {resolve,join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190').replace(/\/$/,'');
const proposalButton=process.env.ASPEN_TEST_AI==='remote'?'发送给模型':'本地生成提案';
const dir=await mkdtemp(join(tmpdir(),'aspen-e2e-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('Timed out waiting for browser state')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;const timer=setTimeout(()=>{pending.delete(n);fail(Error(`CDP ${method} timed out`))},15000);pending.set(n,{done:value=>{clearTimeout(timer);done(value)},fail:error=>{clearTimeout(timer);fail(error)}});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);if(!p)return;pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
async function api(path,options){const r=await fetch(origin+path,options);if(!r.ok)throw Error(`HTTP ${r.status}: ${await r.text()}`);return r.json()}
const post=body=>({method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify(body)});
let child,browser;
try{
 child=spawn(chrome,['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
 const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json(),page=await cdp(target.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:1500,height:1050,deviceScaleFactor:1,mobile:false});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 await waitFor(()=>evaluate("!!document.querySelector('input[type=file]')"));await evaluate("window.confirm=()=>true");const doc=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'input[type=file]'});
 const model=JSON.parse(await readFile(resolve('fixtures/synthetic/fine-methanol-water.json'),'utf8'));
 model.streams[0].boundary={side:'from',material:'合成测试物料'.repeat(30),location:'合成测试来源'.repeat(30),area:'ISBL'};
 const sourcePath=join(dir,'long-boundary-synthetic.json');await writeFile(sourcePath,JSON.stringify(model));
 await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[sourcePath]});
 await waitFor(()=>evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent.includes('首次保存会同时归档源文件'))"));await waitFor(()=>evaluate("document.querySelector('[data-cell-id=\"boundary:in:feed\"]')?.textContent.includes('合成测试来源')"));
 const data=await evaluate(`(()=>{const n=document.querySelector('[data-cell-id="boundary:in:feed"]'),rect=e=>{const b=e.getBoundingClientRect();return {left:b.left,right:b.right,top:b.top,bottom:b.bottom}};return {texts:[...n.querySelectorAll('text')].map(e=>({text:e.textContent,box:rect(e)})),outline:rect(n.querySelector('path'))}})()`);
 const [material,destination,scope]=data.texts,o=data.outline;assert.ok(destination.text.length>=170);assert.ok(material.text.length>=170);
 assert.ok(destination.box.right<=o.right+1&&destination.box.left>=o.left-1&&destination.box.top>=o.top-1&&destination.box.bottom<=o.bottom+1,'来源文字越界');
 assert.ok(scope.box.top>=destination.box.bottom-1&&scope.box.bottom<=o.bottom+1,'界区文字与来源重叠或越界');
 console.log(JSON.stringify({status:'PASS',scenario:'180-character synthetic boundary fields',materialCharacters:material.text.length,locationCharacters:destination.text.length,inside:true,nonOverlapping:true}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
