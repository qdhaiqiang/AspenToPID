// Synthetic PFD interaction check using real Chrome mouse input and a disposable profile.
import {spawn} from 'node:child_process';
import {mkdtemp, readFile, rm, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190/').replace(/\/$/,'');
if(process.env.ASPEN_TEST_ALLOW_WRITES!=='1'||!process.env.ASPEN_TEST_URL||new URL(origin).port==='3188'||!['127.0.0.1','localhost'].includes(new URL(origin).hostname))throw Error('需显式提供隔离服务，本测试会创建图纸');
const work=await mkdtemp(join(tmpdir(),'aspen-group-check-'));
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const x=await fn();if(x)return x}catch(e){error=e}await sleep(100)}throw error||Error('Timed out waiting for browser state')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;pending.set(n,{done,fail});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
async function api(path){const r=await fetch(origin+path);if(!r.ok)throw Error(`HTTP ${r.status}`);return r.json()}
let child,browser;
try{
 const before=new Set((await api('/api/assets/drawing')).items.map(x=>x.id));
 child=spawn(chrome,['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(work,'profile')}`],{stdio:'ignore'});
 const port=await waitFor(async()=>(await readFile(join(work,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
 browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json();
 const page=await cdp(target.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:1600,height:1100,deviceScaleFactor:1,mobile:false});
 async function evalPage(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 const click=text=>evalPage(`[...document.querySelectorAll('button')].find(e=>e.textContent.trim()===${JSON.stringify(text)}&&!e.disabled)?.click()`);
 await waitFor(()=>evalPage("document.querySelectorAll('.x6-node[data-cell-id^=\"unit:\"]').length===5"));
 const name=`合成设备整体拖动 ${Date.now()}`;
 await click('图纸版本');
 await waitFor(()=>evalPage("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 await evalPage(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');
 const row=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>!before.has(x.id)&&x.name===name));
 const initial=await api(`/api/assets/drawing/${row.id}/versions/1`);
 const seed=structuredClone(initial.snapshot);
 seed.routes['stream:feed']=[{x:380,y:530},{x:430,y:550}];
 seed.drawing_book.sheets.find(s=>s.id===seed.drawing_book.active_id).snapshot.routes=structuredClone(seed.routes);
 const seeded=await fetch(`${origin}/api/assets/drawing/${row.id}/versions`,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({expected_version:1,snapshot:seed,message:'合成手工折点'})});
 assert.equal(seeded.status,201,await seeded.text());
 const base=await api(`/api/assets/drawing/${row.id}/versions/2`);
 await waitFor(()=>evalPage("!![...document.querySelectorAll('button')].find(e=>e.textContent==='刷新图纸列表'&&!e.disabled)"));
 await click('刷新图纸列表');
 await waitFor(()=>evalPage(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)})?.parentElement.textContent.includes('V2')`));
 await evalPage(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);
 await sleep(300);await click('确认替换');
 await click('流程图');
 await waitFor(()=>evalPage("document.querySelectorAll('.x6-node[data-cell-id^=\"unit:\"]').length===5"));
 await click('展开模型树');
 await waitFor(()=>evalPage("document.querySelectorAll('.model-unit-row input[type=checkbox]').length===5"));
 await evalPage("[...document.querySelectorAll('.model-unit-row input[type=checkbox]')].slice(0,2).forEach(e=>e.click())");
 await waitFor(()=>evalPage("document.querySelectorAll('.x6-node.is-bulk-selected').length===2"));
 const ids=['column-01','condenser-01','reflux-drum-01'];
 const rects=()=>evalPage(`Object.fromEntries(${JSON.stringify(ids)}.map(id=>{const e=document.querySelector('.x6-node[data-cell-id="unit:'+id+'"]'),r=e.getBoundingClientRect();return [id,{x:r.x,y:r.y,w:r.width,h:r.height}]}))`);
 const positions=()=>evalPage(`Object.fromEntries(${JSON.stringify(ids)}.map(id=>{const e=document.querySelector('.x6-node[data-cell-id="unit:'+id+'"]');const m=e.getAttribute('transform').match(/translate\\(([-.0-9]+)[, ]+([-.0-9]+)\\)/);return [id,{x:Number(m[1]),y:Number(m[2])}]}))`);
 async function drag(id,dx,dy){const b=(await rects())[id],x=b.x+b.w/2,y=b.y+b.h*0.35;await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x,y});await page.send('Input.dispatchMouseEvent',{type:'mousePressed',x,y,button:'left',buttons:1,clickCount:1});for(let i=1;i<=8;i++)await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:x+dx*i/8,y:y+dy*i/8,button:'left',buttons:1});await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:x+dx,y:y+dy,button:'left',buttons:0,clickCount:1});await sleep(400)}
 const old=await positions();await drag('column-01',55,25);const moved=await positions();
 const delta=id=>({x:moved[id].x-old[id].x,y:moved[id].y-old[id].y});
 const a=delta(ids[0]),b=delta(ids[1]),c=delta(ids[2]);
 assert.ok(Math.hypot(a.x,a.y)>10,JSON.stringify({old,moved}));
 assert.ok(Math.abs(a.x-b.x)<1 && Math.abs(a.y-b.y)<1,JSON.stringify({a,b}));
 assert.ok(Math.abs(c.x)<1 && Math.abs(c.y)<1,JSON.stringify(c));
 assert.ok(await evalPage("document.body.innerText.includes('物流连接和手工折点未改变')"));
 await drag('reflux-drum-01',35,10);
 const single=await positions();
 assert.deepEqual(single[ids[0]],moved[ids[0]]);assert.deepEqual(single[ids[1]],moved[ids[1]]);
 assert.notDeepEqual(single[ids[2]],moved[ids[2]]);
 await click('撤销');await waitFor(async()=>{const r=await positions();return r[ids[2]].x===moved[ids[2]].x && r[ids[2]].y===moved[ids[2]].y});
 await click('撤销');await waitFor(async()=>{const r=await positions();return Math.abs(r[ids[0]].x-old[ids[0]].x)<1 && Math.abs(r[ids[1]].x-old[ids[1]].x)<1});
 await click('重做');await waitFor(async()=>{const r=await positions();return Math.abs(r[ids[0]].x-moved[ids[0]].x)<1 && Math.abs(r[ids[1]].x-moved[ids[1]].x)<1});
 await click('保存图纸版本');
 await waitFor(async()=>(await api(`/api/assets/drawing/${row.id}`)).version===3);
 const saved=await api(`/api/assets/drawing/${row.id}/versions/3`);
 assert.deepEqual(saved.snapshot.case,base.snapshot.case);
 assert.deepEqual(saved.snapshot.routes,base.snapshot.routes);
 assert.ok(saved.snapshot.positions['unit:column-01']&&saved.snapshot.positions['unit:condenser-01']);
 assert.equal(saved.snapshot.edit_journal.filter(e=>e.event===':move-nodes').length,1);
 await click('图纸版本');
 await waitFor(()=>evalPage(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evalPage(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);
 await sleep(300);await click('确认替换');
 await click('流程图');
 await waitFor(async()=>{const r=await positions();return ids.slice(0,2).every(id=>r[id].x===moved[id].x && r[id].y===moved[id].y)});
 await sleep(1500);
 let review='';
 for(let i=0;i<4;i++){
   await click('检查当前布局');
   review=await waitFor(()=>evalPage("[...document.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('请重新检查')||t.includes('检查失败'))"));
   if(review.includes('检查完成'))break;
   await sleep(1500);
 }
 assert.ok(review.includes('检查完成'),review);
 const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-group-drag.png',Buffer.from(screenshot.data,'base64'));
 console.log(JSON.stringify({status:'PASS',drawing:row.id,delta:a,layout:review,screenshot:'/tmp/aspen-group-drag.png',note:'synthetic PFD; engineering review not performed'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(work,{recursive:true,force:true})}
