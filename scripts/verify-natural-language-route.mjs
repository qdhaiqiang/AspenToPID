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
 const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
 browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json(),page=await cdp(target.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:1500,height:1050,deviceScaleFactor:1,mobile:false});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 const click=text=>evaluate(`[...document.querySelectorAll('button')].find(e=>e.textContent.trim()===${JSON.stringify(text)}&&!e.disabled)?.click()`);
 await waitFor(()=>evaluate("!!document.querySelector('input[type=file]')"));
 await evaluate("window.confirm=()=>true");console.log("e2e: importing synthetic JSON");
 const sourcePath=resolve('fixtures/synthetic/fine-methanol-water.json'),source=await readFile(sourcePath);
 const doc=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'input[type=file]'});
 await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[sourcePath]});
 await waitFor(()=>evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent.includes('首次保存会同时归档源文件'))"));
 console.log('e2e: source imported');await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 const name=`合成全流程 ${Date.now()}`;
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const drawing=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 console.log('e2e: first version saved');const v1=await api(`/api/assets/drawing/${drawing.id}/versions/1`),pageId=v1.snapshot.drawing_book.active_id;
 const sourceResponse=await fetch(`${origin}/api/drawings/${drawing.id}/versions/1/input-sources/${pageId}/file`);assert.equal(sourceResponse.status,200);assert.deepEqual(Buffer.from(await sourceResponse.arrayBuffer()),source);
 await click('流程图');await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"stream:feed\"] path[pointer-events=\"none\"]')"),60000);await sleep(700);
 const path=()=>evaluate("document.querySelector('[data-cell-id=\"stream:feed\"] path[pointer-events=\"none\"]')?.getAttribute('d')");const initial=await path();
 if(process.env.ASPEN_TEST_SELECTED_STREAM==='1'){
   await click('展开模型树');await waitFor(()=>evaluate("!![...document.querySelectorAll('.model-browser button.tree-item')].find(e=>e.querySelector('small')?.textContent==='feed')"));
   await evaluate("[...document.querySelectorAll('.model-browser button.tree-item')].find(e=>e.querySelector('small')?.textContent==='feed').click()");
 }
 await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.includes('AI 自然语言改图')).click()");await waitFor(()=>evaluate("!!document.querySelector('#proposal-command')"));
 await evaluate(`(()=>{const e=document.querySelector('#proposal-command');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(e,${JSON.stringify(process.env.ASPEN_TEST_SELECTED_STREAM==='1'?'把选中的物流的折点设为 300,400；500,400':'把物流 feed 的折点设为 300,400；500,400')});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await waitFor(()=>evaluate(`[...document.querySelectorAll('button')].some(b=>b.textContent===${JSON.stringify(proposalButton)}&&!b.disabled)`));await click(proposalButton);
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='确认应用到草稿') && document.querySelectorAll('.proposal-ghost circle').length===2"));
 assert.equal(await path(),initial,'预览前修改了线路');assert.equal((await api(`/api/assets/drawing/${drawing.id}`)).version,1);
 const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-route-proposal-preview.png',Buffer.from(screenshot.data,'base64'));
 await click('确认应用到草稿');await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('物流折点已更新')"));
 const changed=await waitFor(async()=>{const p=await path();return p&&p!==initial&&p});
 await click('绘图编辑');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='撤销'&&!b.disabled)"));await click('撤销');await waitFor(async()=>(await path())===initial);
 await click('重做');await waitFor(async()=>(await path())===changed);await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===2);
 const v2=await api(`/api/assets/drawing/${drawing.id}/versions/2`),route=[{x:300,y:400},{x:500,y:400}];assert.deepEqual(v2.snapshot.routes['stream:feed'],route);assert.deepEqual(v2.snapshot.case,v1.snapshot.case);
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));await click('流程图');
 await waitFor(async()=>(await path())===changed,60000);assert.deepEqual((await api(`/api/assets/drawing/${drawing.id}/versions/2`)).snapshot.routes['stream:feed'],route);
 await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.includes('AI 自然语言改图')).click()");await waitFor(()=>evaluate("!!document.querySelector('#proposal-command')"));
 const resetCommand=process.env.ASPEN_ROUTE_RESET_BY_NAME==='1'?'请把物流 进料 的路线恢复为自动走线。':'把物流 feed 的路线恢复为自动走线';
 await evaluate(`(()=>{const e=document.querySelector('#proposal-command');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(e,${JSON.stringify(resetCommand)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await waitFor(()=>evaluate(`[...document.querySelectorAll('button')].some(b=>b.textContent===${JSON.stringify(proposalButton)}&&!b.disabled)`));await click(proposalButton);
 await waitFor(()=>evaluate("document.querySelector('.proposal-card')?.textContent.includes('当前手工折点') && !!document.querySelector('[data-cell-id=\"stream:feed\"].proposal-affected')"),60000);
 assert.equal(await path(),changed,'重置预览改变了路线');await click('确认应用到草稿');await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('该物流已恢复自动走线')"));
 await waitFor(async()=>(await path())===initial,60000);await click('绘图编辑');await click('撤销');await waitFor(async()=>(await path())===changed,60000);
 await click('重做');await waitFor(async()=>(await path())===initial,60000);await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===3);
 const v3=await api(`/api/assets/drawing/${drawing.id}/versions/3`);assert.equal(Object.hasOwn(v3.snapshot.routes,'stream:feed'),false);assert.deepEqual(v3.snapshot.case,v1.snapshot.case);
 await click('撤销');await waitFor(async()=>(await path())===changed,60000);await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===4);
 assert.deepEqual((await api(`/api/assets/drawing/${drawing.id}/versions/4`)).snapshot.routes['stream:feed'],route);
 await click('展开模型树');await waitFor(()=>evaluate("!![...document.querySelectorAll('.model-browser button.tree-item')].find(e=>e.querySelector('small')?.textContent==='feed')"));
 await evaluate("[...document.querySelectorAll('.model-browser button.tree-item')].find(e=>e.querySelector('small')?.textContent==='feed').click()");
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='恢复自动走线'&&!b.disabled)"));await click('恢复自动走线');
 await waitFor(()=>evaluate("document.body.innerText.includes('已恢复该物流的自动走线')"));await waitFor(async()=>(await path())===initial,60000);
 await click('绘图编辑');await click('撤销');await waitFor(async()=>(await path())===changed,60000);await click('重做');await waitFor(async()=>(await path())===initial,60000);
 await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===5);const v5=await api(`/api/assets/drawing/${drawing.id}/versions/5`);
 assert.equal(Object.hasOwn(v5.snapshot.routes,'stream:feed'),false);assert.deepEqual(v5.snapshot.case,v1.snapshot.case);
 console.log(JSON.stringify({status:'PASS',mode:proposalButton,drawing:drawing.id,versions:[1,2,3,4,5],preview:'two waypoints and route reset, no mutation',undoRedo:true,directReset:true,modelAndEndpointsUnchanged:true,reopened:true,screenshot:'/tmp/aspen-route-proposal-preview.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
