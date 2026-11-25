// Synthetic PFD: verify stored manual route and its rendered path after reopening.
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
 const v1=await api(`/api/assets/drawing/${row.id}/versions/1`),snapshot=structuredClone(v1.snapshot),route=[{x:300.25,y:340.35},{x:400.75,y:340.15}];
 snapshot.positions['unit:column-01']={x:500,y:100};snapshot.routes['stream:feed']=route;
 const active=snapshot.drawing_book.sheets.find(s=>s.id===snapshot.drawing_book.active_id).snapshot;active.positions=structuredClone(snapshot.positions);active.routes=structuredClone(snapshot.routes);
 const saved=await fetch(`${origin}/api/assets/drawing/${row.id}/versions`,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({expected_version:1,snapshot,message:'合成手工折点'})});assert.equal(saved.status,201,await saved.clone().text());
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');
 await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);
 await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));await click('流程图');
 await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"stream:feed\"]')"),60000);await sleep(700);
 await evaluate(`(()=>{const f=window.fetch.bind(window);window.fetch=async(...args)=>{const r=await f(...args);if(String(args[0]).includes('/api/pfd/layout-review')){window.__routeSpec=JSON.parse(args[1].body);window.__routeReport=await r.clone().json()}return r}})()`);
 await evaluate("document.querySelector('.pfd-review button').click()");await waitFor(()=>evaluate('!!window.__routeReport'));
 const assertWaypoints=(spec,nodePosition)=>{const edge=spec.edges.find(e=>e.id==='stream:feed');assert.ok(edge?.points?.length>=3);
   const nodeBox=spec.nodes.find(n=>n.id==='unit:column-01').bbox,dx=nodePosition.x-nodeBox[0],dy=nodePosition.y-nodeBox[1];
   const points=edge.points.map(([x,y])=>({x:x+dx,y:y+dy}));
   for(const vertex of route)assert.ok(points.slice(1).some((b,i)=>{const a=points[i],x=b.x-a.x,y=b.y-a.y,len=x*x+y*y,t=Math.max(0,Math.min(1,((vertex.x-a.x)*x+(vertex.y-a.y)*y)/(len||1)));return Math.hypot(vertex.x-a.x-t*x,vertex.y-a.y-t*y)<0.2}),`线路没有经过人工折点 ${JSON.stringify(vertex)}`);
 };
 assertWaypoints(await evaluate('window.__routeSpec'),snapshot.positions['unit:column-01']);
 const saved2=await api(`/api/assets/drawing/${row.id}/versions/2`);assert.deepEqual(saved2.snapshot.routes['stream:feed'],route);
 assert.deepEqual(saved2.snapshot.case.streams.find(s=>s.id==='feed'),v1.snapshot.case.streams.find(s=>s.id==='feed'));
 const selector='[data-cell-id="unit:column-01"]',initial=await evaluate(`document.querySelector('${selector}').getAttribute('transform')`);
 const box=await evaluate(`(()=>{const r=document.querySelector('${selector}').getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height*.4}})()`);
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:box.x,y:box.y});await page.send('Input.dispatchMouseEvent',{type:'mousePressed',x:box.x,y:box.y,button:'left',buttons:1,clickCount:1});
 for(let i=1;i<=8;i++)await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:box.x+25*i/8,y:box.y+10*i/8,button:'left',buttons:1});
 await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:box.x+25,y:box.y+10,button:'left',buttons:0,clickCount:1});await sleep(500);
 const moved=await evaluate(`document.querySelector('${selector}').getAttribute('transform')`);assert.notEqual(moved,initial);await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${row.id}`)).version===3);
 const v3=await api(`/api/assets/drawing/${row.id}/versions/3`);assert.deepEqual(v3.snapshot.routes['stream:feed'],route);assert.deepEqual(v3.snapshot.case.streams.find(s=>s.id==='feed'),v1.snapshot.case.streams.find(s=>s.id==='feed'));
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));await click('流程图');
 await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"stream:feed\"]')"),60000);assert.equal(await evaluate(`document.querySelector('${selector}').getAttribute('transform')`),moved);await sleep(700);
 await evaluate(`(()=>{const f=window.fetch.bind(window);window.fetch=async(...args)=>{const r=await f(...args);if(String(args[0]).includes('/api/pfd/layout-review')){window.__routeSpec=JSON.parse(args[1].body);window.__routeReport=await r.clone().json()}return r}})()`);
 await evaluate("document.querySelector('.pfd-review button').click()");await waitFor(()=>evaluate('!!window.__routeReport'));assertWaypoints(await evaluate('window.__routeSpec'),v3.snapshot.positions['unit:column-01']);
 console.log(JSON.stringify({status:'PASS',drawing:row.id,versions:[1,2,3],manualRoutePreserved:true,streamEndpointsPreserved:true,nodeMoveSaved:true,reopened:true}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
