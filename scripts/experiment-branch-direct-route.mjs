import {spawn} from 'node:child_process';
import {mkdtemp,readFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
if (process.env.ASPEN_TEST_ALLOW_WRITES !== '1' || !process.env.ASPEN_TEST_URL) throw new Error('Set ASPEN_TEST_URL to an isolated test service and ASPEN_TEST_ALLOW_WRITES=1; this script creates test drawings.');
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3285').replace(/\/$/,'');
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const dir=await mkdtemp(join(tmpdir(),'aspen-book-promotion-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('Timed out')}
async function api(path){const r=await fetch(origin+path);if(!r.ok)throw Error(`HTTP ${r.status}`);return r.json()}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id,timer=setTimeout(()=>{pending.delete(n);fail(Error('CDP timeout: '+method))},15000);pending.set(n,{done:v=>{clearTimeout(timer);done(v)},fail:e=>{clearTimeout(timer);fail(e)}});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
let child,browser;
try{
 const list=(await api('/api/assets/drawing')).items;
 let targetDrawing,before,source;
 for(const row of list.filter(x=>x.name.startsWith('合成支路草稿'))){const v=await api(`/api/assets/drawing/${row.id}?branch_model=1`);if(v.snapshot.case.schema_version==='0.3.0'&&!v.snapshot.pid){source=v;break}}
 assert.ok(source,'requires isolated synthetic PFD branch drawing');
 const snapshot=structuredClone(source.snapshot),route=[{x:320,y:450},{x:430,y:450}],other=[{x:930,y:700}];
 snapshot.routes['stream:ui-branch-a']=route;snapshot.routes['stream:ui-branch-b']=other;
 if(snapshot.drawing_book){const active=snapshot.drawing_book.sheets.find(x=>x.id===snapshot.drawing_book.active_id).snapshot;active.routes=structuredClone(snapshot.routes)}
 const name=`合成支路路线重置 ${Date.now()}`;
 const response=await fetch(origin+'/api/assets/drawing?branch_model=1',{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify({name,snapshot})});
 assert.equal(response.status,201);before=await response.json();targetDrawing={id:before.id,name};
 child=spawn(chrome,['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
 const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
 browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const t=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json();const page=await cdp(t.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:1500,height:1050,deviceScaleFactor:1,mobile:false});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 const click=text=>evaluate(`[...document.querySelectorAll('button')].find(e=>e.textContent.trim()===${JSON.stringify(text)}&&!e.disabled)?.click()`);
 await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');
 await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(targetDrawing.name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(targetDrawing.name)}).parentElement.parentElement.querySelector('button').click()`);
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='确认替换')"));await click('确认替换');
 await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(targetDrawing.name)}`));
 await click('流程图');
 if(await evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='展开模型树')")) await click('展开模型树');
 await waitFor(()=>evaluate("[...document.querySelectorAll('.model-browser button.tree-item')].some(e=>e.querySelector('small')?.textContent==='ui-branch-a')"));
 await evaluate("[...document.querySelectorAll('.model-browser button.tree-item')].find(e=>e.querySelector('small')?.textContent==='ui-branch-a').click()");
 await waitFor(()=>evaluate("document.body.innerText.includes('连接点 junction-ui/out-a')"));
 assert.equal(await evaluate("document.querySelector('#entity-name').disabled"),true);
 assert.ok(await evaluate("document.body.innerText.includes('支路临时预览')"));
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='恢复自动走线'&&!e.disabled)"));
 await click('恢复自动走线');await waitFor(()=>evaluate("document.body.innerText.includes('已恢复该物流的自动走线')"));
 await click('绘图编辑');await click('撤销');await evaluate("[...document.querySelectorAll('.model-browser button.tree-item')].find(e=>e.querySelector('small')?.textContent==='ui-branch-a').click()");
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='恢复自动走线'&&!e.disabled)"));
 await click('绘图编辑');await click('重做');await evaluate("[...document.querySelectorAll('.model-browser button.tree-item')].find(e=>e.querySelector('small')?.textContent==='ui-branch-a').click()");
 await waitFor(()=>evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent==='恢复自动走线')?.disabled"));
 await click('保存图纸版本');
 const saved=await waitFor(async()=>{const d=await api(`/api/assets/drawing/${targetDrawing.id}?branch_model=1`);return d.version===2?d:null});
 assert.equal(Object.hasOwn(saved.snapshot.routes,'stream:ui-branch-a'),false);assert.deepEqual(saved.snapshot.routes['stream:ui-branch-b'],other);
 assert.deepEqual(saved.snapshot.case,before.snapshot.case);assert.deepEqual((await api(`/api/assets/drawing/${targetDrawing.id}/versions/1?branch_model=1`)).snapshot,before.snapshot);
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');
 await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(targetDrawing.name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(targetDrawing.name)}).parentElement.parentElement.querySelector('button').click()`);
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='确认替换')"));await click('确认替换');
 await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(targetDrawing.name)}`));
 if(await evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='展开模型树')")) await click('展开模型树');
 await waitFor(()=>evaluate("[...document.querySelectorAll('.model-browser button.tree-item')].some(e=>e.querySelector('small')?.textContent==='ui-branch-a')"));
 await evaluate("[...document.querySelectorAll('.model-browser button.tree-item')].find(e=>e.querySelector('small')?.textContent==='ui-branch-a').click()");
 await waitFor(()=>evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent==='恢复自动走线')?.disabled"));
 await waitFor(()=>evaluate("[...document.querySelectorAll('.model-browser button.tree-item')].some(e=>e.querySelector('small')?.textContent==='junction-ui')"));
 await evaluate("[...document.querySelectorAll('.model-browser button.tree-item')].find(e=>e.querySelector('small')?.textContent==='junction-ui').click()");
 await waitFor(()=>evaluate("document.body.innerText.includes('连接点端口与物流')"));
 const panel=await evaluate("[...document.querySelectorAll('.inspector-section')].find(e=>e.innerText.includes('连接点端口与物流'))?.innerText");
 for(const text of ['in · 输入','out-a · 输出','out-b · 输出','合成支路 A','合成支路 B','原料','unknown']) assert.ok(panel.includes(text),`missing ${text}: ${panel}`);
 assert.equal(await evaluate("document.querySelector('#entity-name').value"),'合成连接点');
 assert.equal(await evaluate("document.querySelector('#entity-name').disabled"),true);
 await evaluate("[...document.querySelectorAll('.model-browser button.tree-item')].find(e=>e.querySelector('small')?.textContent==='ui-branch-a').click()");
 await click('适应画布');await sleep(500);
 await waitFor(()=>evaluate("!!document.querySelector('[data-testid=graph] [data-cell-id=\"junction:junction-ui\"] circle')"));
 const point=await evaluate("(()=>{const r=document.querySelector('[data-testid=graph] [data-cell-id=\"junction:junction-ui\"] circle').getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height/2}})()");
 console.log('junction click',point,await evaluate(`(()=>{const e=document.elementFromPoint(${point.x},${point.y});return {tag:e?.tagName,html:e?.outerHTML?.slice(0,250),owner:e?.closest('[data-cell-id]')?.getAttribute('data-cell-id')}})()`));
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:point.x,y:point.y});
 await page.send('Input.dispatchMouseEvent',{type:'mousePressed',x:point.x,y:point.y,button:'left',buttons:1,clickCount:1});
 await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:point.x,y:point.y,button:'left',buttons:0,clickCount:1});
 await waitFor(()=>evaluate("document.querySelector('#entity-name')?.value==='合成连接点'"));
 const v2=saved;
 await evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.includes('AI 自然语言改图')).click()");
 await waitFor(()=>evaluate("!!document.querySelector('#proposal-command')"));
 await evaluate("(()=>{const e=document.querySelector('#proposal-command');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(e,'把选中的连接点向右移动 50');e.dispatchEvent(new Event('input',{bubbles:true}))})()");
 const proposalButton=process.env.ASPEN_TEST_AI==='remote'?'发送给模型':'本地生成提案';await waitFor(()=>evaluate(`[...document.querySelectorAll('button')].some(e=>e.textContent===${JSON.stringify(proposalButton)}&&!e.disabled)`));await click(proposalButton);try { await waitFor(()=>evaluate("!!document.querySelector('.proposal-ghost rect')"),60000); } catch (_) { throw Error('AI panel: '+await evaluate("document.querySelector('.chat-section')?.innerText")); }
 assert.equal((await api(`/api/assets/drawing/${targetDrawing.id}?branch_model=1`)).version,2);
 await click('确认应用到草稿');await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('连接点已移动')"));
 await click('绘图编辑');await click('撤销');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='重做'&&!e.disabled)"));await click('重做');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='撤销'&&!e.disabled)"));await click('保存图纸版本');
 const v3=await waitFor(async()=>{const d=await api(`/api/assets/drawing/${targetDrawing.id}?branch_model=1`);return d.version===3?d:null});
 assert.equal(v3.snapshot.positions['junction:junction-ui'].x-v2.snapshot.positions['junction:junction-ui'].x,50);
 assert.deepEqual(v3.snapshot.case,v2.snapshot.case);assert.deepEqual(v3.snapshot.routes,v2.snapshot.routes);
 console.log(JSON.stringify({status:'PASS',correctJunctionEndpoint:true,unsupportedControlsDisabled:true,resetUndoRedo:true,junctionInspectable:true,junctionNaturalLanguage:true,mode:process.env.ASPEN_TEST_AI==='remote'?'model':'local',modelUnchanged:true,otherRoutePreserved:true,oldVersionPreserved:true}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
