// Local boundary-move proposal; optional authorized input, never sends a model request.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {resolve,join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190').replace(/\/$/,'');
const remote=process.env.ASPEN_TEST_AI==='remote';
if(remote&&process.argv[2])throw Error('远程模型联测仅允许脚本内置合成案例');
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
 await page.send('Emulation.setDeviceMetricsOverride',{width:Number(process.env.ASPEN_TEST_WIDTH||1500),height:Number(process.env.ASPEN_TEST_HEIGHT||1050),deviceScaleFactor:1,mobile:false});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 const click=text=>evaluate(`[...document.querySelectorAll('button')].find(e=>e.textContent.trim()===${JSON.stringify(text)}&&!e.disabled)?.click()`);
 await waitFor(()=>evaluate("!!document.querySelector('input[type=file]')"));
 await evaluate("window.confirm=()=>true");console.log("e2e: importing JSON");
 await evaluate("(()=>{const f=window.fetch.bind(window);window.__modelRequests=0;window.fetch=(...a)=>{if(String(a[0]).includes('/api/ai/proposal'))window.__modelRequests++;return f(...a)}})()");
 const sourcePath=resolve(process.argv[2]||'fixtures/synthetic/continuous-methanol-water-demo.json'),source=await readFile(sourcePath),model=JSON.parse(source);
 const streamId=process.env.ASPEN_BOUNDARY_STREAM||'feed',side=process.env.ASPEN_BOUNDARY_SIDE||'in',item=model.streams.find(s=>s.id===streamId);
 assert.ok(['in','out'].includes(side),'边界方向须为 in 或 out');
 assert.ok(item&&(side==='in'?item.from==null&&item.to!=null:item.to==null&&item.from!=null),'测试物流须有一个图外端和一个设备端');
 const sideName=side==='in'?'输入':'输出',opposite=side==='in'?'输出':'输入';
 const boundarySelector=`[data-cell-id="boundary:${side}:${streamId}"]`,unitSelector=`[data-cell-id="unit:${model.units[0].id}"]`;
 const doc=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'input[type=file]'});await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[sourcePath]});
 await waitFor(()=>evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent.includes('首次保存会同时归档源文件'))"));
 await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 const name=`图外连接符提案验证 ${Date.now()}`;await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const drawing=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 const v1=await api(`/api/assets/drawing/${drawing.id}/versions/1`),pageId=v1.snapshot.drawing_book.active_id;assert.deepEqual(v1.snapshot.case,model);
 const archived=await fetch(`${origin}/api/drawings/${drawing.id}/versions/1/input-sources/${pageId}/file`);assert.equal(archived.status,200);assert.deepEqual(Buffer.from(await archived.arrayBuffer()),source);
 await click('流程图');await waitFor(()=>evaluate(`!!document.querySelector(${JSON.stringify(unitSelector)})`));
 await waitFor(()=>evaluate(`!!document.querySelector(${JSON.stringify(boundarySelector)})`));
 const transform=()=>evaluate(`document.querySelector(${JSON.stringify(boundarySelector)}).getAttribute('transform')`);const before=await transform();
 await click('适应画布');await sleep(500);
 const point=await evaluate(`(()=>{const r=document.querySelector(${JSON.stringify(boundarySelector)}).getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height/2}})()`);
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:point.x,y:point.y});await page.send('Input.dispatchMouseEvent',{type:'mousePressed',x:point.x,y:point.y,button:'left',buttons:1,clickCount:1});await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:point.x,y:point.y,button:'left',buttons:0,clickCount:1});
 await click('展开模型树');await waitFor(()=>evaluate(`!![...document.querySelectorAll('.model-browser button.tree-item')].find(e=>e.querySelector('small')?.textContent===${JSON.stringify(streamId)})`));
 await waitFor(()=>evaluate(`[...document.querySelectorAll('.model-browser button.tree-item.selected')].some(e=>e.querySelector('small')?.textContent===${JSON.stringify(streamId)})`));
 await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.includes('AI 自然语言改图')).click()");await waitFor(()=>evaluate("!!document.querySelector('#proposal-command')"));
 const setCommand=async text=>evaluate(`(()=>{const e=document.querySelector('#proposal-command');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(e,${JSON.stringify(text)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 const button=remote?'发送给模型':'本地生成提案';
 await setCommand(process.env.ASPEN_BOUNDARY_BY_NAME ? `请把物流 ${item.name} 的${sideName}连接符往右移 50。` : `把选中的物流的${sideName}连接符向右移动 50`);await waitFor(()=>evaluate(`[...document.querySelectorAll('button')].some(b=>b.textContent===${JSON.stringify(button)}&&!b.disabled)`));await click(button);
 await waitFor(()=>evaluate(`!!document.querySelector('.proposal-ghost rect') && document.querySelector('.proposal-card')?.textContent.includes(${JSON.stringify('图外'+sideName+'连接符')})`),60000);
 await waitFor(()=>evaluate(`(()=>{const c=document.querySelector('[data-testid="graph"]')?.getBoundingClientRect(),g=document.querySelector('.proposal-ghost rect')?.getBoundingClientRect();return !!c&&!!g&&c.width>=250&&g.left>=Math.max(c.left,0)&&g.right<=Math.min(c.right,innerWidth)&&g.top>=Math.max(c.top,0)&&g.bottom<=Math.min(c.bottom,innerHeight)})()`));
 assert.equal(await transform(),before);assert.equal((await api(`/api/assets/drawing/${drawing.id}`)).version,1);
 await writeFile('/tmp/aspen-boundary-proposal.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
 await click('确认应用到草稿');await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('图外连接符已移动')"));
 const after=await transform(),pos=t=>{const m=/translate\(\s*(-?[0-9.]+)[, ]+\s*(-?[0-9.]+)\s*\)/.exec(t||'');assert.ok(m);return [+m[1],+m[2]]};const a=pos(before),b=pos(after);assert.equal(b[0]-a[0],50);assert.equal(b[1],a[1]);
 await click('绘图编辑');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='撤销'&&!b.disabled)"));await click('撤销');await waitFor(async()=>(await transform())===before);await click('重做');await waitFor(async()=>(await transform())===after);
 await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===2);const v2=await api(`/api/assets/drawing/${drawing.id}/versions/2`);assert.deepEqual(v2.snapshot.case,model);assert.deepEqual(v2.snapshot.routes,v1.snapshot.routes);
 assert.equal(await evaluate('window.__modelRequests'),remote?1:0,'模型请求次数与所选模式不符');
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));await click('流程图');await waitFor(async()=>(await transform())===after);
 await click('整页显示');await sleep(1200);await waitFor(()=>evaluate("!![...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled)"));
 await evaluate("[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled).click()");
 const review=await waitFor(()=>evaluate("[...document.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('未完成布局检查')||t.includes('请重新检查'))"),60000);
 await writeFile('/tmp/aspen-boundary-proposal-review.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
 await evaluate("(()=>{const f=window.fetch.bind(window);window.__modelRequests=0;window.fetch=(...a)=>{if(String(a[0]).includes('/api/ai/proposal'))window.__modelRequests++;return f(...a)}})()");
 await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.includes('AI 自然语言改图')).click()");await waitFor(()=>evaluate("!!document.querySelector('#proposal-command')"));
 await setCommand(`把物流 ${streamId} 的${opposite}边界向右移动 50`);await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='本地生成提案'&&!b.disabled)"));await click('本地生成提案');
 try{await waitFor(()=>evaluate(`document.querySelector('.chat-section')?.innerText.includes(${JSON.stringify('没有图外'+opposite+'连接符')})`),6000)}catch(e){throw Error('无效连接符提示：'+await evaluate("document.querySelector('.chat-section')?.innerText"))}
 assert.equal(await transform(),after);assert.equal((await api(`/api/assets/drawing/${drawing.id}`)).version,2);
 assert.equal(await evaluate('window.__modelRequests'),0,'本地测试不应向模型发送工艺数据');
 console.log(JSON.stringify({status:'PASS',drawing:drawing.id,versions:[1,2],source:sourcePath,streamId,side,modelRequests:remote?1:0,sourceBytesArchived:true,selectedStream:true,preview:true,undoRedo:true,reopened:true,invalidBoundaryRejected:true,modelAndRoutesUnchanged:true,review,screenshot:'/tmp/aspen-boundary-proposal.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
