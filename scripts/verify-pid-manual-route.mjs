// Synthetic, non-engineering P&ID signal draft, review and history exercise.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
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
 const name=`合成手工折点 ${Date.now()}`;await click('图纸版本');await field('图纸名称',name);await click('保存图纸版本');
 const row=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 const v1=await api(`/api/assets/drawing/${row.id}/versions/1`),snapshot=structuredClone(v1.snapshot),route=[{x:300,y:340},{x:400,y:340}];
 snapshot.positions['unit:column-01']={x:500,y:100};snapshot.routes['stream:feed']=route;
 const active=snapshot.drawing_book.sheets.find(s=>s.id===snapshot.drawing_book.active_id).snapshot;active.positions=structuredClone(snapshot.positions);active.routes=structuredClone(snapshot.routes);
 const saved=await fetch(`${origin}/api/assets/drawing/${row.id}/versions`,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({expected_version:1,snapshot,message:'合成手工折点'})});assert.equal(saved.status,201,await saved.clone().text());
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');
 await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);
 await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));await click('P&ID 初稿');await click('生成阀门与仪表候选');await waitFor(()=>evaluate("document.querySelectorAll('.pid-list-item').length>0"));
 await evaluate(`(()=>{const f=window.fetch.bind(window);window.fetch=async(...args)=>{const r=await f(...args);if(String(args[0]).includes('/api/pfd/layout-review')){window.__routeSpec=JSON.parse(args[1].body);window.__routeReport=await r.clone().json()}return r}})()`);
 await waitFor(()=>evaluate("document.body.innerText.includes('已尝试整理') || document.body.innerText.includes('自动标注未完成')"));
 await evaluate("document.querySelector('.pid-drawing .pfd-review button').click()");await waitFor(()=>evaluate('!!window.__routeReport'));
 const spec=await evaluate('window.__routeSpec'),report=await evaluate('window.__routeReport');
 const box=spec.nodes.find(n=>n.id==='unit:column-01').bbox,edge=spec.edges.find(e=>e.id==='stream:feed');
 const dx=850-box[0],dy=100-box[1];const actual=edge.points.map(([x,y])=>[Math.round((x+dx)*10)/10,Math.round((y+dy)*10)/10]);
 console.log(JSON.stringify({status:'CHECK',actual,box,report:report.counts}));
 assert.ok(actual.some(([x,y])=>Math.abs(x-510)<1&&Math.abs(y-340)<1));assert.ok(actual.some(([x,y])=>Math.abs(x-680)<1&&Math.abs(y-340)<1));
 assert.deepEqual((await api(`/api/assets/drawing/${row.id}/versions/2`)).snapshot.routes['stream:feed'],route);
 await evaluate("document.querySelector('.pid-drawing').scrollIntoView({block:'center'})");await sleep(300);const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-pid-manual-route.png',Buffer.from(screenshot.data,'base64'));
 assert.equal(report.status,'INCOMPLETE');console.log(JSON.stringify({status:'PASS',drawing:row.id,scaled:actual,saved:route,geometry:report.counts,screenshot:'/tmp/aspen-pid-manual-route.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
