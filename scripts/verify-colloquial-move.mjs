// Remote model browser integration with synthetic data only.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {resolve,join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190').replace(/\/$/,'');
if(process.env.ASPEN_TEST_ALLOW_WRITES!=='1'||!process.env.ASPEN_TEST_URL||new URL(origin).port==='3188'||!['127.0.0.1','localhost'].includes(new URL(origin).hostname))throw Error('需显式提供隔离服务，本测试会创建合成图纸');
const useModel=process.env.ASPEN_NL_MODE==='model';
const realCase=process.env.ASPEN_NL_REAL_CASE;if(useModel&&realCase)throw Error('真实工艺数据只允许使用本地测试');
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
 await evaluate("window.confirm=()=>true");console.log(realCase?'e2e: importing provided Aspen contract locally':'e2e: importing synthetic JSON');
 if(realCase)await evaluate("(()=>{const original=window.fetch.bind(window);window.__modelPosts=0;window.fetch=(url,options)=>{if(String(url).startsWith('/api/ai/')&&options?.method==='POST')window.__modelPosts++;return original(url,options)}})()");
 const sourcePath=resolve(realCase||'fixtures/synthetic/continuous-methanol-water-demo.json'),source=await readFile(sourcePath),model=JSON.parse(source);
 const unitId=realCase?'T101CONT':'column-01',targetName=realCase?'T101CONT':'T-101',unitSelector=`[data-cell-id="unit:${unitId}"]`;
 const status=await api('/api/ai/status');if(useModel)assert.equal(status.enabled,true,'隔离服务没有配置模型');
 const doc=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'input[type=file]'});await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[sourcePath]});
 await waitFor(()=>evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent.includes('首次保存会同时归档源文件'))"));
 await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 const name=`合成模型联测 ${Date.now()}`;await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const drawing=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 const v1=await api(`/api/assets/drawing/${drawing.id}/versions/1`),pageId=v1.snapshot.drawing_book.active_id;assert.deepEqual(v1.snapshot.case,model);
 await click('流程图');await waitFor(()=>evaluate(`!!document.querySelector(${JSON.stringify(unitSelector)})`));
 const transform=()=>evaluate(`document.querySelector(${JSON.stringify(unitSelector)}).getAttribute('transform')`);const before=await transform();
 await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.includes('AI 自然语言改图')).click()");await waitFor(()=>evaluate("!!document.querySelector('#proposal-command')"));
 const command=`请把设备 ${targetName} 往右挪 50 个画布单位。`;
 await evaluate(`(()=>{const e=document.querySelector('#proposal-command');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(e,${JSON.stringify(command)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await waitFor(()=>evaluate(`[...document.querySelectorAll('button')].some(b=>b.textContent===${JSON.stringify(useModel?'发送给模型':'本地生成提案')}&&!b.disabled)`));await click(useModel?'发送给模型':'本地生成提案');
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='确认应用到草稿') && !!document.querySelector('.proposal-ghost')"),60000);
 await writeFile(`/tmp/aspen-colloquial-${realCase?'real-local':useModel?'model':'local'}-preview.png`,Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));assert.equal((await api(`/api/assets/drawing/${drawing.id}`)).version,1);assert.equal(await transform(),before);
 await click('确认应用到草稿');await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('设备已移动')"));const after=await waitFor(async()=>{const value=await transform();return value&&value!==before?value:null});
 const pos=t=>{const m=/translate\(\s*(-?[0-9.]+)[, ]+\s*(-?[0-9.]+)\s*\)/.exec(t||'');assert.ok(m);return [+m[1],+m[2]]};const a=pos(before),b=pos(after);assert.equal(b[0]-a[0],50);assert.equal(b[1],a[1]);
 await click('绘图编辑');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='撤销'&&!b.disabled)"));
 await click('撤销');await waitFor(async()=>(await transform())===before);await click('重做');await waitFor(async()=>(await transform())===after);
 await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===2);const v2=await api(`/api/assets/drawing/${drawing.id}/versions/2`);assert.deepEqual(v2.snapshot.case,model);
 const archived=await fetch(`${origin}/api/drawings/${drawing.id}/versions/2/input-sources/${pageId}/file`);assert.equal(archived.status,200);assert.deepEqual(Buffer.from(await archived.arrayBuffer()),source);
 if(realCase)assert.equal(await evaluate('window.__modelPosts'),0,'真实工艺数据不应发送模型请求');
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));
 await click('流程图');await waitFor(()=>evaluate(`!!document.querySelector(${JSON.stringify(unitSelector)})`));assert.equal(await transform(),after);
 console.log(JSON.stringify({status:'PASS',mode:useModel?'model':'local',drawing:drawing.id,versions:[1,2],data:realCase?'provided Aspen contract; local only':'synthetic only',command,move:{dx:50,dy:0},preview:'confirmed before apply',undoRedo:true,reopened:true,nativePicker:'not exercised'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
