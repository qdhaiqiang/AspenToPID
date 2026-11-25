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
 const name=`合成提案确认 ${crypto.randomUUID()}`;
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const drawing=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 const v1=await api(`/api/assets/drawing/${drawing.id}/versions/1`);
 await click('流程图');await evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.includes('AI 自然语言改图')).click()");
 await waitFor(()=>evaluate("!!document.querySelector('#proposal-command')"));
 async function propose(text){await evaluate(`(()=>{const e=document.querySelector('#proposal-command');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(e,${JSON.stringify(text)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='本地生成提案'&&!b.disabled)"));await click('本地生成提案');try{await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='确认应用到草稿')"),6000)}catch(e){throw Error('提案失败 '+text+'：'+await evaluate("document.querySelector('.chat-section')?.innerText"))}}
 async function save(version){await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===version)}
 const line=await evaluate(`(()=>{const viewport=document.querySelector('.x6-graph-svg-viewport'),path=document.querySelector('[data-cell-id="stream:feed"] path[pointer-events="none"]');if(!viewport||!path)throw Error('找不到物流路径');const m=viewport.getCTM().inverse().multiply(path.getCTM()),len=path.getTotalLength(),p=path.getPointAtLength(len*0.5).matrixTransform(m),a=path.getPointAtLength(len*0.5-2).matrixTransform(m),b=path.getPointAtLength(len*0.5+2).matrixTransform(m),d=Math.hypot(b.x-a.x,b.y-a.y);if(d<0.1)throw Error('物流切线无效');return {x1:Math.round(p.x-30*(b.y-a.y)/d),y1:Math.round(p.y+30*(b.x-a.x)/d),x2:Math.round(p.x+30*(b.y-a.y)/d),y2:Math.round(p.y-30*(b.x-a.x)/d)}})()`);
 await propose(`画线 从 ${line.x1},${line.y1} 到 ${line.x2},${line.y2}`);await click('确认应用到草稿');
 await waitFor(()=>evaluate("document.body.innerText.includes('图面线条已添加')"));await save(2);
 const v2=await api(`/api/assets/drawing/${drawing.id}/versions/2`);assert.deepEqual(v2.snapshot.case.streams,v1.snapshot.case.streams);assert.equal(v2.snapshot.annotations.length,1);
 await evaluate(`(()=>{const original=window.fetch.bind(window);window.fetch=async(...args)=>{const response=await original(...args);if(args[0]==='/api/pfd/layout-review'){window.__annotationSpec=JSON.parse(args[1].body);window.__annotationReport=await response.clone().json()}return response}})()`);
 await evaluate("[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled)?.click()");
 await waitFor(()=>evaluate("!!window.__annotationReport"));const spec=await evaluate('window.__annotationSpec'),report=await evaluate('window.__annotationReport');
 const id='annotation:'+v2.snapshot.annotations[0].id;assert.ok(spec.annotations.some(a=>a.id===id));assert.ok(!spec.edges.some(e=>e.id===id));
 assert.ok(report.findings.some(f=>f.code==='ANNOTATION_PIPE_CONTACT'&&f.severity==='WARN'&&f.objects.includes(id)&&f.objects.includes('stream:feed')),JSON.stringify(report.findings));
 await waitFor(()=>evaluate("[...document.querySelectorAll('.pfd-review li')].some(li=>li.innerText.includes('自由线条与物流接触')&&li.innerText.includes('[feed]'))"));
 await evaluate("[...document.querySelectorAll('.pfd-review li')].find(li=>li.innerText.includes('自由线条与物流接触')&&li.innerText.includes('[feed]')).querySelector('button').click()");
 assert.ok(await evaluate(`!!document.querySelector('[data-cell-id="stream:feed"].layout-review-highlight') && !![...document.querySelectorAll('.layout-review-highlight')].find(x=>x.getAttribute('data-cell-id')===${JSON.stringify(id)})`));
 const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-free-line-app.png',Buffer.from(screenshot.data,'base64'));
 await propose(`删除图面线条 ${v2.snapshot.annotations[0].id}`);await click('确认应用到草稿');await waitFor(()=>evaluate("document.body.innerText.includes('图面线条已删除')"));await save(3);
 const v3=await api(`/api/assets/drawing/${drawing.id}/versions/3`);assert.equal(v3.snapshot.annotations.length,0);assert.deepEqual(v3.snapshot.case.streams,v1.snapshot.case.streams);
 await evaluate("window.__annotationReport=null;[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled)?.click()");
 await waitFor(()=>evaluate("!!window.__annotationReport"));assert.ok(!(await evaluate('window.__annotationReport')).findings.some(f=>f.code==='ANNOTATION_PIPE_CONTACT'));
 console.log(JSON.stringify({status:'PASS',drawing:drawing.id,versions:[1,2,3],contact:'warning with both targets',processTopology:'unchanged',afterDeletion:'warning removed',review:{errors:report.counts.ERROR,warnings:report.counts.WARN},screenshot:'/tmp/aspen-free-line-app.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
