// Isolated real-run browser verification. Supply an authorized raw run JSON as argv[2].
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
 await waitFor(()=>evaluate("!!document.querySelector('input[type=file]')"));
 await evaluate("window.confirm=()=>true");console.log("e2e: importing real T101CONT run JSON");
 const sourcePath=resolve(process.argv[2]||'');if(!process.argv[2])throw Error('请传入原始 T101CONT 运行 JSON 路径');
 const source=await readFile(sourcePath),raw=JSON.parse(source);
 const doc=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'label[title*="T101CONT"] input[type=file]'});
 assert.ok(input.nodeId,'找不到 T101CONT 导入入口');await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[sourcePath]});
 await waitFor(()=>evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent.includes('首次保存会同时归档源文件'))"));
 console.log('e2e: raw source imported');await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 const name=`真实 Aspen 数据验证 ${Date.now()}`;
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const drawing=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 const v1=await api(`/api/assets/drawing/${drawing.id}/versions/1`),pageId=v1.snapshot.drawing_book.active_id;
 const archived=await fetch(`${origin}/api/drawings/${drawing.id}/versions/1/input-sources/${pageId}/file`);assert.equal(archived.status,200);assert.deepEqual(Buffer.from(await archived.arrayBuffer()),source);
 const model=v1.snapshot.case;assert.equal(model.case_id,raw.case_id);assert.equal(model.units.length,1);assert.equal(model.units[0].id,'T101CONT');assert.equal(model.streams.length,3);
 for(const stream of model.streams){const actual=raw.streams[stream.id];assert.ok(actual);assert.equal(stream.mass_flow_kg_h,actual.mass_flow_kg_h);assert.equal(stream.pressure_pa_abs,actual.pressure_pa);assert.equal(stream.temperature_k,actual.temperature_c+273.15);for(const [id,c] of Object.entries(actual.components))assert.equal(stream.mass_fractions[id],c.mass_fraction)}
 assert.deepEqual(model.streams.map(s=>[s.id,s.from?.port_id||null,s.to?.port_id||null]),[['FEED',null,'F-IN'],['DIST','LD-OUT',null],['BOTTOM','B-OUT',null]]);
 console.log('e2e: archived original and checked values');await click('流程图');await sleep(700);await evaluate("[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled)?.click()");
 const review=await waitFor(()=>evaluate("[...document.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('未完成布局检查')||t.includes('请重新检查'))"));
 const nodeTransform=()=>evaluate("document.querySelector('[data-cell-id=\"unit:T101CONT\"]')?.getAttribute('transform')");
 const beforeTransform=await nodeTransform();assert.ok(beforeTransform, '塔图元未显示坐标');
 const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-real-pfd-20261015.png',Buffer.from(screenshot.data,'base64'));
 await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.includes('AI 自然语言改图')).click()");await waitFor(()=>evaluate("!!document.querySelector('#proposal-command')"));
 await evaluate("(()=>{const e=document.querySelector('#proposal-command');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(e,'把设备 T101CONT 向右移动 50');e.dispatchEvent(new Event('input',{bubbles:true}))})()");await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='本地生成提案'&&!b.disabled)"));await click('本地生成提案');
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='确认应用到草稿') && !!document.querySelector('.proposal-ghost')"));assert.equal((await api(`/api/assets/drawing/${drawing.id}`)).version,1);
 await click('确认应用到草稿');await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('设备已移动')"));const afterTransform=await nodeTransform();
 const parsePosition=t=>{const m=/translate\(\s*(-?[0-9.]+)[, ]+\s*(-?[0-9.]+)\s*\)/.exec(t||'');assert.ok(m, `无法解析图元坐标：${t}`);return [+m[1],+m[2]]};
 const before=parsePosition(beforeTransform),after=parsePosition(afterTransform);assert.equal(after[0]-before[0],50);assert.equal(after[1],before[1]);
 await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===2);
 const v2=await api(`/api/assets/drawing/${drawing.id}/versions/2`);assert.deepEqual(v2.snapshot.case,model);assert.ok(v2.snapshot.positions['unit:T101CONT']);
 const archived2=await fetch(`${origin}/api/drawings/${drawing.id}/versions/2/input-sources/${pageId}/file`);assert.equal(archived2.status,200);assert.deepEqual(Buffer.from(await archived2.arrayBuffer()),source);
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));
 await click('流程图');await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"unit:T101CONT\"]')"));assert.deepEqual((await api(`/api/assets/drawing/${drawing.id}/versions/2`)).snapshot.positions,v2.snapshot.positions);
 console.log(JSON.stringify({status:'PASS',case_id:raw.case_id,drawing:drawing.id,versions:[1,2],sourceBytes:source.length,naturalLanguageMove:'local rule, preview, confirmed, saved and reopened',review,screenshot:'/tmp/aspen-real-pfd-20261015.png',nativePicker:'not exercised',engineeringApproval:'not performed'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
