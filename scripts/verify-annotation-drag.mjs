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
 await propose('画线 从 900,800 到 1100,900');await click('确认应用到草稿');
 await waitFor(()=>evaluate("document.body.innerText.includes('图面线条已添加')"));await save(2);
 const before=(await api(`/api/assets/drawing/${drawing.id}/versions/2`)).snapshot,annotation=before.annotations[0],selector=`[data-cell-id="annotation:${annotation.id}"]`;
 await waitFor(()=>evaluate(`!!document.querySelector(${JSON.stringify(selector)})`));
 async function startPoint(){return evaluate(`(()=>{const e=document.querySelector(${JSON.stringify(selector)}).querySelector('path'),r=e.getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height/2}})()`)}
 async function drag(cancel=false){const p=await startPoint();await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:p.x,y:p.y});await page.send('Input.dispatchMouseEvent',{type:'mousePressed',x:p.x,y:p.y,button:'left',buttons:1,clickCount:1});await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:p.x+60,y:p.y+30,button:'left',buttons:1});if(cancel)await page.send('Input.dispatchKeyEvent',{type:'keyDown',key:'Escape',code:'Escape'});await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:p.x+60,y:p.y+30,button:'left',buttons:0,clickCount:1});}
 const pathBefore=await evaluate(`document.querySelector(${JSON.stringify(selector)}).querySelector('path').getAttribute('d')`);await drag(true);await sleep(400);assert.equal(await evaluate(`document.querySelector(${JSON.stringify(selector)}).querySelector('path').getAttribute('d')`),pathBefore);assert.equal((await api(`/api/assets/drawing/${drawing.id}`)).version,2);
 const debugPoint=await startPoint();console.log('hit',debugPoint,await evaluate(`document.elementFromPoint(${debugPoint.x},${debugPoint.y})?.outerHTML.slice(0,500)`));
 await drag();try{await waitFor(()=>evaluate("document.body.innerText.includes('图面线条已移动')"),7000)}catch(e){await writeFile('/tmp/aspen-annotation-debug.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));throw e}await save(3);
 const moved=(await api(`/api/assets/drawing/${drawing.id}/versions/3`)).snapshot;assert.equal(moved.annotations.length,1);assert.notDeepEqual(moved.annotations[0].points,annotation.points);assert.deepEqual(moved.case,before.case);
 const delta=moved.annotations[0].points.map((p,i)=>({x:p.x-annotation.points[i].x,y:p.y-annotation.points[i].y}));assert.ok(delta.every(p=>Math.abs(p.x-delta[0].x)<0.02&&Math.abs(p.y-delta[0].y)<0.02));
 await click('绘图编辑');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='撤销'&&!b.disabled)"));await click('撤销');await waitFor(()=>evaluate("document.body.innerText.includes('已更新草稿')"));await save(4);
 assert.deepEqual((await api(`/api/assets/drawing/${drawing.id}/versions/4`)).snapshot.annotations[0].points,annotation.points);
 await click('重做');await waitFor(()=>evaluate("document.body.innerText.includes('已更新草稿')"));await save(5);assert.deepEqual((await api(`/api/assets/drawing/${drawing.id}/versions/5`)).snapshot.annotations[0].points,moved.annotations[0].points);
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));
 await click('流程图');await waitFor(()=>evaluate(`!!document.querySelector(${JSON.stringify(selector)})`));assert.deepEqual((await api(`/api/assets/drawing/${drawing.id}/versions/5`)).snapshot.annotations[0].points,moved.annotations[0].points);
 await evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.includes('AI 自然语言改图')).click()");await waitFor(()=>evaluate("!!document.querySelector('#proposal-command')"));
 await propose(`删除图面线条 ${annotation.id}`);await click('适应画布');await sleep(500);const hit2=await startPoint();console.log('hit2',hit2,await evaluate(`document.elementFromPoint(${hit2.x},${hit2.y})?.outerHTML.slice(0,350)`));await drag();try{await waitFor(()=>evaluate("document.body.innerText.includes('图面线条已移动')"),7000)}catch(e){await writeFile('/tmp/aspen-annotation-stale-debug.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));throw e}await click('确认应用到草稿');
 await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('数据或位置已变化')"));await save(6);
 const v6=(await api(`/api/assets/drawing/${drawing.id}/versions/6`)).snapshot;assert.equal(v6.annotations.length,1);assert.notDeepEqual(v6.annotations[0].points,moved.annotations[0].points);assert.deepEqual(v6.case,before.case);
 await evaluate("document.querySelector('.layer-controls summary').click()");await evaluate("[...document.querySelectorAll('.layer-row')].find(e=>e.querySelector('span').textContent==='图面标注').querySelectorAll('input')[1].click()");await sleep(300);
 const lockedPath=await evaluate(`document.querySelector(${JSON.stringify(selector)}).querySelector('path').getAttribute('d')`);await drag();await sleep(300);assert.equal(await evaluate(`document.querySelector(${JSON.stringify(selector)}).querySelector('path').getAttribute('d')`),lockedPath);assert.equal((await api(`/api/assets/drawing/${drawing.id}`)).version,6);
 await evaluate("[...document.querySelectorAll('.layer-row')].find(e=>e.querySelector('span').textContent==='图面标注').querySelectorAll('input')[1].click()");await sleep(200);
 const selectPoint=await startPoint();await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:selectPoint.x,y:selectPoint.y});await page.send('Input.dispatchMouseEvent',{type:'mousePressed',x:selectPoint.x,y:selectPoint.y,button:'left',buttons:1,clickCount:1});await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:selectPoint.x,y:selectPoint.y,button:'left',buttons:0,clickCount:1});
 await waitFor(()=>evaluate("document.body.innerText.includes('图面审查批注')"));
 if(!await evaluate("!!document.querySelector('#proposal-command')")){await evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.includes('AI 自然语言改图')).click()");await waitFor(()=>evaluate("!!document.querySelector('#proposal-command')"));}
 if(process.env.ASPEN_TEST_AI==='remote'){
   await evaluate("(()=>{const f=window.fetch.bind(window);window.__annotationRequests=[];window.fetch=(...a)=>{if(String(a[0]).includes('/api/ai/annotation-proposal'))window.__annotationRequests.push(JSON.parse(a[1].body));return f(...a)}})()");
   await evaluate("(()=>{const e=document.querySelector('#proposal-command');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(e,'请把选中的线条往右移 50');e.dispatchEvent(new Event('input',{bubbles:true}))})()");
   await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='发送给模型'&&!b.disabled)"));await click('发送给模型');
   try{await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='确认应用到草稿') && !!document.querySelector('.proposal-ghost polyline')"),60000)}catch(e){throw Error('模型线条提案失败：'+await evaluate("document.querySelector('.chat-section')?.innerText"))}
   const requests=await evaluate('window.__annotationRequests');assert.equal(requests.length,1);assert.deepEqual(Object.keys(requests[0]).sort(),['annotation','text']);assert.equal(requests[0].annotation.kind,'polyline');assert.equal(requests[0].annotation.id,annotation.id);
 } else await propose('把选中的线条向右移动 50');
 await waitFor(()=>evaluate("!!document.querySelector('.proposal-ghost polyline')"));assert.equal((await api(`/api/assets/drawing/${drawing.id}`)).version,6);
 await writeFile('/tmp/aspen-annotation-proposal.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
 await click('确认应用到草稿');await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('已提交图面线条移动')"));await save(7);
 const v7=(await api(`/api/assets/drawing/${drawing.id}/versions/7`)).snapshot;assert.deepEqual(v7.annotations[0].points,v6.annotations[0].points.map(p=>({x:p.x+50,y:p.y})));assert.deepEqual(v7.case,before.case);
 await propose(`把图面线条 ${annotation.id} 向右移动 50`);await click('适应画布');await sleep(300);await drag();await waitFor(()=>evaluate("document.body.innerText.includes('图面线条已移动')"));await click('确认应用到草稿');
 await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('数据或位置已变化')"));await save(8);
 const v8=(await api(`/api/assets/drawing/${drawing.id}/versions/8`)).snapshot;assert.equal(v8.annotations.length,1);assert.notDeepEqual(v8.annotations[0].points,v7.annotations[0].points);assert.deepEqual(v8.case,before.case);
 console.log(JSON.stringify({status:'PASS',drawing:drawing.id,versions:[2,3,4,5,6,7,8],delta,cancel:true,lock:true,undo:true,redo:true,reopened:true,staleDeleteBlocked:true,naturalLanguageMove:true,staleMoveBlocked:true,caseUnchanged:true}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
