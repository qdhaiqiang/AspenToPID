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
 await propose('把设备 连续精馏塔 的名称改为 合成测试塔');await click('确认应用到草稿');
 await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('变更已应用到草稿')"));await save(2);
 const v2=await api(`/api/assets/drawing/${drawing.id}/versions/2`);assert.equal(v2.snapshot.case.units.find(u=>u.id==='column-01').name,'合成测试塔');assert.deepEqual((await api(`/api/assets/drawing/${drawing.id}/versions/1`)).snapshot,v1.snapshot);
 await propose('把物流 S-101 温度设为 25 C');await click('确认应用到草稿');
 await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('工况修改已提交')"));
 await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('变更已应用到草稿') || document.querySelector('.chat-section')?.innerText.includes('工况修改已提交')"));
 await sleep(500);await save(3);const v3=await api(`/api/assets/drawing/${drawing.id}/versions/3`);assert.equal(v3.snapshot.case.streams.find(s=>s.id==='feed').temperature_k,298.15);
 await propose('把合成测试塔向右移动 50');await click('确认应用到草稿');
 await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('设备已移动')"));await save(4);
 const v4=await api(`/api/assets/drawing/${drawing.id}/versions/4`);assert.ok(v4.snapshot.positions['unit:column-01']);
 await propose('把合成测试塔向右移动 50');
 const start=await evaluate(`(()=>{const r=document.querySelector('[data-cell-id="unit:column-01"]').getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height/2}})()`);
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:start.x,y:start.y});await page.send('Input.dispatchMouseEvent',{type:'mousePressed',x:start.x,y:start.y,button:'left',buttons:1,clickCount:1});
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:start.x+45,y:start.y,button:'left',buttons:1});await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:start.x+45,y:start.y,button:'left',buttons:0,clickCount:1});await sleep(800);
 await click('确认应用到草稿');await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('数据或位置已变化')"));
 assert.equal((await api(`/api/assets/drawing/${drawing.id}`)).version,4);assert.deepEqual((await api(`/api/assets/drawing/${drawing.id}/versions/4`)).snapshot,v4.snapshot);
 await save(5);
 await propose('新增设备 extra-1 名称 测试设备 类型 other 入口 in 左 出口 out 右');await click('确认应用到草稿');
 await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"unit:extra-1\"]')"));await save(6);
 assert.ok((await api(`/api/assets/drawing/${drawing.id}/versions/6`)).snapshot.case.units.some(u=>u.id==='extra-1'));
 await propose('删除设备 extra-1');await click('确认应用到草稿');
 await waitFor(()=>evaluate("!document.querySelector('[data-cell-id=\"unit:extra-1\"]')"));await save(7);
 assert.ok(!(await api(`/api/assets/drawing/${drawing.id}/versions/7`)).snapshot.case.units.some(u=>u.id==='extra-1'));
 await propose('画线 从 3000,3000 到 3200,3000');
 await waitFor(()=>evaluate(`(()=>{const c=document.querySelector('[data-testid="graph"]')?.getBoundingClientRect(),g=document.querySelector('.proposal-ghost polyline')?.getBoundingClientRect();return !!c&&!!g&&g.left>=c.left&&g.right<=c.right&&g.top>=c.top&&g.bottom<=c.bottom})()`));
 assert.equal(await evaluate("document.querySelectorAll('[data-cell-id^=\"annotation:\"]').length"),0,'放弃前不应新增图元');
 await click('放弃提案');
 await waitFor(()=>evaluate("!document.querySelector('.proposal-ghost')"));
 await propose('画线 从 100,100 到 300,200');
 await waitFor(()=>evaluate("!!document.querySelector('.proposal-ghost polyline')"));
 assert.equal(await evaluate("document.querySelectorAll('[data-cell-id^=\"annotation:\"]').length"),0,'确认前不应新增图元');
 assert.equal((await api(`/api/assets/drawing/${drawing.id}`)).version,7);
 await writeFile('/tmp/aspen-draw-proposal-preview.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
 await click('确认应用到草稿');
 await waitFor(()=>evaluate("document.body.innerText.includes('图面线条已添加')"));await save(8);
 const marked=(await api(`/api/assets/drawing/${drawing.id}/versions/8`)).snapshot.annotations;assert.equal(marked.length,1);
 await propose(`删除图面线条 ${marked[0].id}`);await click('确认应用到草稿');
 await waitFor(()=>evaluate("document.body.innerText.includes('图面线条已删除') && document.body.innerText.includes('不改变工艺连接')"));await save(9);
 assert.equal((await api(`/api/assets/drawing/${drawing.id}/versions/9`)).snapshot.annotations.length,0);
 await propose('把设备 T-101 位号改为 T-998');await click('确认应用到草稿');await sleep(500);await save(10);
 assert.equal((await api(`/api/assets/drawing/${drawing.id}/versions/10`)).snapshot.case.units.find(u=>u.id==='column-01').tag,'T-998');
 await evaluate("[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled)?.click()");
 const review=await waitFor(()=>evaluate("[...document.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('未完成布局检查')||t.includes('请重新检查'))"));
 const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-proposal-operations.png',Buffer.from(screenshot.data,'base64'));
 console.log(JSON.stringify({status:'PASS',drawing:drawing.id,version:10,operations:['add','delete','draw','delete-annotation','set-tag'],review,screenshot:'/tmp/aspen-proposal-operations.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
