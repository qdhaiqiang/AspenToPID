// Remote model browser integration with synthetic data only.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {resolve,join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190').replace(/\/$/,'');
if(process.env.ASPEN_TEST_ALLOW_WRITES!=='1'||!process.env.ASPEN_TEST_URL||!['127.0.0.1','localhost'].includes(new URL(origin).hostname))throw Error('需显式指定允许写入的本机隔离服务');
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
 const sourcePath=resolve('fixtures/synthetic/continuous-methanol-water-demo.json'),source=await readFile(sourcePath),model=JSON.parse(source);
 const status={};
 const doc=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'input[type=file]'});await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[sourcePath]});
 await waitFor(()=>evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent.includes('首次保存会同时归档源文件'))"));
 await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 const name=`合成模型联测 ${Date.now()}`;await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const drawing=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 const v1=await api(`/api/assets/drawing/${drawing.id}/versions/1`),pageId=v1.snapshot.drawing_book.active_id;assert.deepEqual(v1.snapshot.case,model);
 await click('流程图');await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"unit:column-01\"]')"));
 const transform=()=>evaluate("document.querySelector('[data-cell-id=\"unit:reflux-pump-01\"]').getAttribute('transform')");
 const tower=()=>evaluate("document.querySelector('[data-cell-id=\"unit:column-01\"]').getAttribute('transform')");
 await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"unit:reflux-pump-01\"]')"));
 const before=await transform(),towerBefore=await tower();
 const pos=t=>{const m=/translate\(\s*(-?[0-9.]+)[, ]+\s*(-?[0-9.]+)\s*\)/.exec(t||'');assert.ok(m);return [+m[1],+m[2]]};
 console.log('positions',await evaluate("[...document.querySelectorAll('[data-cell-id^=\"unit:\"]')].map(e=>[e.getAttribute('data-cell-id'),e.getAttribute('transform')])"));assert.notEqual(pos(before)[0],pos(towerBefore)[0]);
 await click('展开模型树');await waitFor(()=>evaluate("!!document.querySelector('input[aria-label=\"批量选择 连续精馏塔\"]')"));
 const choose=label=>evaluate(`document.querySelector('input[aria-label="批量选择 ${label}"]').click()`);
 await click('适应画布');await sleep(500);await click('框选设备');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='取消框选')"));
 const box=await evaluate("(()=>{const a=document.querySelector('[data-cell-id=\"unit:column-01\"]').getBoundingClientRect(),b=document.querySelector('[data-cell-id=\"unit:reflux-pump-01\"]').getBoundingClientRect();const c=document.querySelector('[data-testid=graph]').getBoundingClientRect();return {x1:Math.max(c.left+5,Math.min(a.left,b.left)-5),y1:Math.max(c.top+5,Math.min(a.top,b.top)-5),x2:Math.min(c.right-5,Math.max(a.right,b.right)+5),y2:Math.min(c.bottom-5,Math.max(a.bottom,b.bottom)+5)}})()");
 const start=await evaluate(`(()=>{const c=document.querySelector('[data-testid=graph]').getBoundingClientRect();for(let dy=0;dy<100;dy+=4)for(let dx=0;dx<80;dx+=4){const x=Math.min(c.right-5,${box.x2}+dx),y=Math.max(c.top+5,${box.y1}-dy),e=document.elementFromPoint(x,y);if(e&&c.left<x&&x<c.right&&c.top<y&&y<c.bottom&&e.closest('[data-testid=graph]')&&!e.closest('.x6-cell,.reconnect-handle'))return {x,y}}return null})()`);assert.ok(start,'没有可框选的空白起点');
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:start.x,y:start.y});await page.send('Input.dispatchMouseEvent',{type:'mousePressed',x:start.x,y:start.y,button:'left',buttons:1,clickCount:1});
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:box.x1,y:box.y2,button:'left',buttons:1});await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:box.x1,y:box.y2,button:'left',buttons:0,clickCount:1});
 await sleep(300);console.log('box',box,await evaluate("[...document.querySelectorAll('.model-unit-row input')].map(x=>[x.getAttribute('aria-label'),x.checked])"));await waitFor(()=>evaluate("document.querySelector('input[aria-label=\"批量选择 连续精馏塔\"]').checked && document.querySelector('input[aria-label=\"批量选择 回流泵\"]').checked"));
 assert.equal(await evaluate("document.querySelectorAll('.model-unit-row input:checked').length"),2);

 await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.includes('AI 自然语言改图')).click()");await waitFor(()=>evaluate("!!document.querySelector('#proposal-command')"));
 const command='请把选中的设备整体向右移动 50 个画布单位。',remote=process.env.ASPEN_TEST_AI==='remote',button=remote?'发送给模型':'本地生成提案';
 const propose=async()=>{await evaluate(`(()=>{const e=document.querySelector('#proposal-command');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(e,${JSON.stringify(command)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);await waitFor(()=>evaluate(`!![...document.querySelectorAll('button')].find(b=>b.textContent===${JSON.stringify(button)}&&!b.disabled)`));await click(button);try{await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='确认应用到草稿') && document.querySelectorAll('.proposal-ghost rect').length===2"),60000)}catch(e){throw Error('提案失败：'+await evaluate("document.querySelector('.chat-section')?.innerText"))}};
 await propose();assert.equal(await transform(),before);assert.equal(await tower(),towerBefore);await writeFile(`/tmp/aspen-bulk-translate-${remote?'model':'local'}-preview.png`,Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
 await choose('回流泵');await click('确认应用到草稿');await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('数据或位置已变化')"));assert.equal(await transform(),before);
 await choose('回流泵');await propose();await click('确认应用到草稿');await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('设备排列已应用')"));
 const after=await transform(),towerAfter=await tower();assert.deepEqual(pos(after),[pos(before)[0]+50,pos(before)[1]]);assert.deepEqual(pos(towerAfter),[pos(towerBefore)[0]+50,pos(towerBefore)[1]]);
 await click('绘图编辑');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='撤销'&&!b.disabled)"));
 await click('撤销');await waitFor(async()=>(await transform())===before);assert.equal(await tower(),towerBefore);await click('重做');await waitFor(async()=>(await transform())===after);assert.equal(await tower(),towerAfter);
 await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===2);const v2=await api(`/api/assets/drawing/${drawing.id}/versions/2`);assert.deepEqual(v2.snapshot.case,model);
 const archived=await fetch(`${origin}/api/drawings/${drawing.id}/versions/2/input-sources/${pageId}/file`);assert.equal(archived.status,200);assert.deepEqual(Buffer.from(await archived.arrayBuffer()),source);
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));
 await click('流程图');await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"unit:column-01\"]')"));assert.equal(await transform(),after);assert.equal(await tower(),towerAfter);
 console.log(JSON.stringify({status:'PASS',host:origin,drawing:drawing.id,versions:[1,2],data:'synthetic only',command,mode:remote?'model':'local',selection:'two units',arrangement:'translate-right-50',staleSelectionRejected:true,preview:'confirmed before apply',undoRedo:true,reopened:true,nativePicker:'not exercised'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
