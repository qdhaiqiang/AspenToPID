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

 const selector='[data-cell-id="unit:column-01"]',transform=()=>evaluate(`document.querySelector(${JSON.stringify(selector)})?.getAttribute('transform')`);
 const initial=await transform(),initialCoordinates=await evaluate(`(()=>{const m=document.querySelector(${JSON.stringify(selector)}).transform.baseVal.consolidate().matrix;return {x:m.e,y:m.f}})()`);
 await evaluate(`(()=>{const f=window.fetch.bind(window);window.__aiRequests=[];window.fetch=async(...args)=>{if(String(args[0]).includes('/api/ai/proposal'))window.__aiRequests.push(JSON.parse(args[1].body).text);return f(...args)}})()`);
 const setCommand=()=>evaluate("(()=>{const e=document.querySelector('#proposal-command');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(e,'把选中的设备向右移动 50');e.dispatchEvent(new Event('input',{bubbles:true}))})()");
 const openAI=async()=>{await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.includes('AI 自然语言改图')).click()");await waitFor(()=>evaluate("!!document.querySelector('#proposal-command')"))};
 const submit=async()=>{await setCommand();await waitFor(()=>evaluate(`[...document.querySelectorAll('button')].some(b=>b.textContent===${JSON.stringify(proposalButton)}&&!b.disabled)`));await click(proposalButton)};
 await openAI();await submit();await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('请先选中一个设备')"));assert.equal((await evaluate('window.__aiRequests')).length,0);
 await click('展开模型树');const choose=async id=>{await waitFor(()=>evaluate(`[...document.querySelectorAll('.model-browser button.tree-item')].some(e=>e.querySelector('small')?.textContent===${JSON.stringify(id)})`));await evaluate(`[...document.querySelectorAll('.model-browser button.tree-item')].find(e=>e.querySelector('small')?.textContent===${JSON.stringify(id)}).click()`)};
 await choose('column-01');await openAI();await submit();await waitFor(()=>evaluate("document.querySelector('.proposal-card')?.textContent.includes('column-01') && !!document.querySelector('.proposal-ghost')"),60000);
 assert.equal(await transform(),initial);if(proposalButton==='发送给模型')assert.equal((await evaluate('window.__aiRequests'))[0],'把设备 column-01向右移动 50');
 await choose('exchanger-01');await openAI();await click('确认应用到草稿');await waitFor(()=>evaluate("document.body.innerText.includes('数据或位置已变化')"));assert.equal(await transform(),initial);
 await choose('column-01');await openAI();await submit();await waitFor(()=>evaluate("document.querySelector('.proposal-card')?.textContent.includes('column-01') && !!document.querySelector('.proposal-ghost')"),60000);
 const shot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-selected-proposal.png',Buffer.from(shot.data,'base64'));
 await click('确认应用到草稿');await waitFor(()=>evaluate("document.body.innerText.includes('设备已移动')"));const changed=await waitFor(async()=>{const v=await transform();return v&&v!==initial&&v});
 await click('绘图编辑');await click('撤销');await waitFor(async()=>(await transform())===initial);await click('重做');await waitFor(async()=>(await transform())===changed);
 await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===2);const v2=await api(`/api/assets/drawing/${drawing.id}/versions/2`);
 assert.deepEqual(v2.snapshot.case,v1.snapshot.case);assert.deepEqual(v2.snapshot.positions['unit:column-01'],{x:initialCoordinates.x+50,y:initialCoordinates.y});
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));await click('流程图');await waitFor(async()=>(await transform())===changed,60000);
 console.log(JSON.stringify({status:'PASS',mode:proposalButton,drawing:drawing.id,versions:[1,2],selectedTarget:true,noSelectionRejected:true,changedSelectionRejected:true,previewUndoRedoReopen:true,modelUnchanged:true,screenshot:'/tmp/aspen-selected-proposal.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
