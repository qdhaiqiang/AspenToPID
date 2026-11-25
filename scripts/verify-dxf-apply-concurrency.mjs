// Synthetic DXF test on an isolated service; no real AutoCAD or signed review.
import {spawn,spawnSync} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190').replace(/\/$/,'');
const failApply=process.env.ASPEN_DXF_TEST_FAILURE==='1';
const dirtyApply=process.env.ASPEN_DXF_TEST_DIRTY==='1';
const dropApply=process.env.ASPEN_DXF_TEST_DROP==='1';
const linePreview=process.env.ASPEN_DXF_TEST_LINE_PREVIEW==='1';
const inputApply=process.env.ASPEN_DXF_TEST_INPUT==='1';
assert.ok([failApply,dirtyApply,dropApply,linePreview,inputApply].filter(Boolean).length<=1);
const dir=await mkdtemp(join(tmpdir(),'aspen-dxf-concurrency-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('timeout')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;pending.set(n,{done,fail});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
async function api(path,options){const r=await fetch(origin+path,options);if(!r.ok)throw Error(`HTTP ${r.status}: ${await r.text()}`);return r.json()}
const post=body=>({method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify(body)});
let child,browser,lineData;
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
 const nameA=`DXF 并发 A ${crypto.randomUUID()}`,nameB=`DXF 并发 B ${crypto.randomUUID()}`;
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(nameA)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const a=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===nameA));
 await waitFor(()=>evaluate(`document.body.innerText.includes(${JSON.stringify(nameA)}) && document.body.innerText.includes('当前 V1')`));
 const saved=await api(`/api/assets/drawing/${a.id}/versions/1`), b=await api('/api/assets/drawing',post({name:nameB,snapshot:saved.snapshot}));
 assert.deepEqual((await api(`/api/assets/drawing/${b.id}/versions/1`)).snapshot,saved.snapshot);
 await click('刷新图纸列表');await waitFor(()=>evaluate(`!![...document.querySelectorAll('.version-row')].find(x=>x.textContent.includes(${JSON.stringify(nameB)}))`));
 const exported=await api('/api/dxf/export',post({drawing_id:a.id,version:1}));
 const python=`import base64,sys\nfrom io import StringIO\nimport ezdxf\nd=ezdxf.read(StringIO(base64.b64decode(sys.stdin.read()).decode('utf-8-sig')))\nfor e in d.modelspace().query('${linePreview?'LWPOLYLINE':'TEXT'}'):\n try: x=[str(v) for code,v in e.get_xdata('ASPEN_PID_P0') if code==1000]\n except ezdxf.DXFValueError: continue\n if x and x[0]=='${linePreview?'STREAM':'LABEL'}':\n  ${linePreview?"p=list(e.get_points('xy')); e.set_points([p[0],(p[0][0]+20,p[0][1]-40),p[-1]],format='xy')":"e.dxf.text='DXF synthetic name'"}\n  break\no=StringIO();d.write(o);sys.stdout.write(o.getvalue())`;
 const edited=spawnSync('.venv/bin/python',['-c',python],{input:exported.base64,encoding:'utf8',maxBuffer:8*1024*1024});assert.equal(edited.status,0,edited.stderr);
 const dxfPath=join(dir,'synthetic-edited.dxf');await writeFile(dxfPath,edited.stdout,'utf8');
 await click('DXF 交换');await waitFor(()=>evaluate("!!document.querySelector('input[accept=\".dxf\"]')"));
 const root=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:root.root.nodeId,selector:'input[accept=".dxf"]'});
 await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[dxfPath]});
 await waitFor(()=>evaluate(linePreview?"document.body.innerText.includes('物流中间折点变化')":"document.body.innerText.includes('物流名称变化')"));
 if(linePreview){
  const report=await api('/api/dxf/inspect',post({drawing_id:a.id,version:1,base64:Buffer.from(edited.stdout).toString('base64')}));
  const item=report.items.find(x=>x.type==='line-bends');assert.ok(item?.line_geometry?.baseline?.length>=2);assert.equal(item.line_geometry.cad.length,3);lineData=item;
  assert.ok(await evaluate("document.querySelectorAll('.dxf-line-preview svg polyline').length===2 && document.body.innerText.includes('网页采纳后会重新走线')"));
  const points=await evaluate("[...document.querySelectorAll('.dxf-line-preview svg polyline')].map(x=>x.getAttribute('points'))");assert.notEqual(points[0],points[1]);
  const shot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-dxf-line-preview.png',Buffer.from(shot.data,'base64'));
 }
 await click('采纳变更');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(x=>x.textContent.includes('审核人（身份未认证）'))"));await evaluate("(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.includes('审核人（身份未认证）')).querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,'合成测试人');e.dispatchEvent(new Event('input',{bubbles:true}))})()");
 if(inputApply){
  await evaluate(`(()=>{const original=window.fetch.bind(window);window.fetch=async(...args)=>{const r=await original(...args);if(String(args[0]).includes('/fixtures/fine-ethanol-water.json')){window.__heldInput=true;await new Promise(resolve=>window.__releaseInput=resolve)}return r}})()`);
  await evaluate("(()=>{const e=document.querySelector('select[aria-label=\"选择内置案例\"]');Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype,'value').set.call(e,'fine-ethanol-water');e.dispatchEvent(new Event('change',{bubbles:true}))})()");
  await waitFor(()=>evaluate('window.__heldInput===true'));
  assert.ok(await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='保存处理结果并创建版本').disabled"),'输入加载期间 DXF 提交未禁用');
  await evaluate('window.__releaseInput()');await waitFor(()=>evaluate("document.querySelector('select[aria-label=\"选择内置案例\"]')?.value==='fine-ethanol-water'"));
  assert.equal((await api(`/api/assets/drawing/${a.id}`)).version,1);
  console.log(JSON.stringify({status:'PASS',a:a.id,apply:'disabled during input loading',aVersion:1}));
 }else{
 await evaluate(`(()=>{const original=window.fetch.bind(window);window.fetch=async(...args)=>{const isApply=args[0]==='/api/dxf/apply';const response=isApply&&${failApply}?new Response(JSON.stringify({error:{message:'合成失败：请重试'}}),{status:422,headers:{'content-type':'application/json'}}):await original(...args);if(isApply){window.__held=true;await new Promise(resolve=>window.__release=resolve);if(${dropApply})throw Error('synthetic response lost')}return response}})()`);
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='保存处理结果并创建版本'&&!b.disabled)"));await click('保存处理结果并创建版本');await waitFor(()=>evaluate('window.__held===true'));
 assert.equal((await api(`/api/assets/drawing/${a.id}`)).version,failApply?1:2);
 await click('图纸版本');await waitFor(()=>evaluate(`!![...document.querySelectorAll('.version-row')].find(x=>x.textContent.includes(${JSON.stringify(nameB)}))`));
 const disabled=await evaluate(`!![...document.querySelectorAll('.version-row')].find(x=>x.textContent.includes(${JSON.stringify(nameB)})).querySelector('button').disabled`);
 assert.equal(disabled,true,'DXF 保存尚未返回时其他图纸仍可打开，迟到响应可能覆盖画布');
 if(dirtyApply){
  await click('流程图');await evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.includes('AI 自然语言改图')).click()");
  await waitFor(()=>evaluate("!!document.querySelector('#proposal-command')"));
  await evaluate("(()=>{const e=document.querySelector('#proposal-command');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(e,'把设备 T-101 名称改为 DXF 等待期间编辑');e.dispatchEvent(new Event('input',{bubbles:true}))})()");
  await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='本地生成提案'&&!b.disabled)"));await click('本地生成提案');
  await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='确认应用到草稿')"));await click('确认应用到草稿');
  await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('变更已应用到草稿')"));
 }
 await evaluate('window.__release()');if(failApply||dropApply){await click('DXF 交换');await waitFor(()=>evaluate(dropApply?"document.body.innerText.includes('结果不确定')":"document.body.innerText.includes('合成失败：请重试')"));if(dropApply)assert.ok(await evaluate("![...document.querySelectorAll('button')].some(b=>b.textContent==='保存处理结果并创建版本')"));await click('图纸版本');if(dropApply)await waitFor(()=>evaluate("document.body.innerText.includes('最新 V2')"))}else if(!dirtyApply)await waitFor(()=>evaluate("document.body.innerText.includes('当前 V2')"));
 if(dirtyApply){
  await click('图纸版本');await waitFor(()=>evaluate("document.body.innerText.includes('未覆盖当前画布')"));
  await click('流程图');assert.ok(await evaluate("document.body.innerText.includes('DXF 等待期间编辑') || [...document.querySelectorAll('.x6-node text')].some(e=>e.textContent.includes('DXF 等待期间编辑'))"));
  const server=await api(`/api/assets/drawing/${a.id}/versions/2`);assert.notEqual(server.snapshot.case.units.find(u=>u.id==='column-01').name,'DXF 等待期间编辑');
  console.log(JSON.stringify({status:'PASS',a:a.id,apply:'new local edit preserved after delayed response',aVersion:2}));
 }else{
 await waitFor(()=>evaluate(`![...document.querySelectorAll('.version-row')].find(x=>x.textContent.includes(${JSON.stringify(nameB)})).querySelector('button').disabled`));
 await evaluate(`[...document.querySelectorAll('.version-row')].find(x=>x.textContent.includes(${JSON.stringify(nameB)})).querySelector('button').click()`);
 await waitFor(()=>evaluate(`document.body.innerText.includes(${JSON.stringify(nameB)}) && document.body.innerText.includes('当前 V1')`));
 assert.deepEqual((await api(`/api/assets/drawing/${b.id}/versions/1`)).snapshot,saved.snapshot);
 if(linePreview){
  const review=await api(`/api/dxf/reviews/${a.id}/2`),item=review.review.items.find(x=>x.key===lineData.key);
  assert.deepEqual(item.line_geometry,lineData.line_geometry);assert.equal(item.decision,'accept');
  const v2=await api(`/api/assets/drawing/${a.id}/versions/2`),streamId=lineData.key.slice('line:'.length,-':bends'.length);
  assert.deepEqual(v2.snapshot.routes[`stream:${streamId}`],lineData.after.map(([x,y])=>({x,y:-y})));
 }
 console.log(JSON.stringify({status:'PASS',a:a.id,b:b.id,apply:failApply?'failure releases lock; no version created':dropApply?'lost response reports uncertainty and refreshes versions':'switch blocked until response',aVersion:failApply?1:2,bVersion:1,...(linePreview?{linePreview:'baseline and modified DXF',screenshot:'/tmp/aspen-dxf-line-preview.png'}:{})}));
 }
 }
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
