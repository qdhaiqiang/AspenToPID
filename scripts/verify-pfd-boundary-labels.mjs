// Browser check of labeled boundary nodes and lines. Supply an authorized contract JSON.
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
 await evaluate("window.confirm=()=>true");console.log("e2e: importing labeled JSON");
 const sourcePath=resolve(process.argv[2]||'');if(!process.argv[2])throw Error('请传入已标号的契约 JSON 路径');
 const source=await readFile(sourcePath),model=JSON.parse(source);
 const doc=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'input[type=file]'});
 await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[sourcePath]});
 await waitFor(()=>evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent.includes('首次保存会同时归档源文件'))"));
 await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 const name=`图外连接标签验证 ${Date.now()}`;
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const drawing=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 const saved=await api(`/api/assets/drawing/${drawing.id}/versions/1`);assert.deepEqual(saved.snapshot.case,model);
 await click('流程图');await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"boundary:in:FEED\"]')"));
 async function verify(){
  for(const [id,number,side] of [['FEED','103','输入 · 来源待定'],['DIST','109','输出 · 去向待定'],['BOTTOM','111','输出 · 去向待定']]){
   const label=model.streams.find(s=>s.id===id).name;
   const b=await evaluate(`document.querySelector('[data-cell-id="boundary:${id==='FEED'?'in':'out'}:${id}"]')?.textContent`);
   const edge=await waitFor(()=>evaluate(`document.querySelector('[data-cell-id="stream:${id}"]')?.textContent`).then(t=>t?.includes(number)?t:null));
   assert.ok(b?.includes(label)&&b.replace(/\s/g,'').includes(side.replace(/\s/g,'')),`${id} 的边界文字不正确：${b}`);assert.ok(edge?.includes(number)&&edge.includes(label),`${id} 的物流文字不正确：${edge}`);
   const badge=await evaluate(`(()=>{const e=document.querySelector('[data-cell-id="stream:${id}"]'),box=e?.querySelector('.x6-edge-label[data-index="1"] rect'),line=e?.querySelector('.x6-edge-label[data-index="1"] line'),path=e?.querySelector('path[pointer-events="none"]');if(!box||!line||!path?.getTotalLength())return null;const point=new DOMPoint(+line.getAttribute('x1'),+line.getAttribute('y1')).matrixTransform(line.getScreenCTM()),matrix=path.getScreenCTM(),length=path.getTotalLength();let distance=Infinity;for(let i=0;i<=400;i++){const p=path.getPointAtLength(length*i/400).matrixTransform(matrix);distance=Math.min(distance,Math.hypot(p.x-point.x,p.y-point.y))}return {distance,boxWidth:+box.getAttribute('width'),boxHeight:+box.getAttribute('height')}})()`);
   assert.ok(badge && badge.boxWidth>0 && badge.boxHeight>0 && badge.distance<3,`${id} 物流号框或引线未落到物流线上：${JSON.stringify(badge)}`);
  }
 }
 await verify();await evaluate("[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled)?.click()");
 const review=await waitFor(()=>evaluate("[...document.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('未完成布局检查')||t.includes('请重新检查'))"));
 const details=await evaluate("document.querySelector('.pfd-review')?.innerText");
 await evaluate("document.querySelector('.pfd-review').style.display='none'");
 const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-pfd-boundary-labels.png',Buffer.from(screenshot.data,'base64'));
 // Drag the actual input connector and verify that its line and number stay attached.
 const selector='[data-cell-id=\"boundary:in:FEED\"]';
 const before=await evaluate(`document.querySelector('${selector}').getAttribute('transform')`);
 const box=await evaluate(`(()=>{const r=document.querySelector('${selector}').getBoundingClientRect();return {x:r.x+r.width*.25,y:r.y+r.height*.6}})()`);
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:box.x,y:box.y});
 await page.send('Input.dispatchMouseEvent',{type:'mousePressed',x:box.x,y:box.y,button:'left',buttons:1,clickCount:1});
 for(let i=1;i<=8;i++)await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:box.x+20*i/8,y:box.y+40*i/8,button:'left',buttons:1});
 await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:box.x+20,y:box.y+40,button:'left',buttons:0,clickCount:1});await sleep(600);
 const moved=await evaluate(`document.querySelector('${selector}').getAttribute('transform')`);assert.notEqual(moved,before,'图外连接符未能拖动');await verify();
 await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===2);
 const saved2=await api(`/api/assets/drawing/${drawing.id}/versions/2`);assert.deepEqual(saved2.snapshot.case,model);assert.ok(saved2.snapshot.positions['boundary:in:FEED']);
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));
 await click('流程图');await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"unit:T101CONT\"]')"));await verify();assert.equal(await evaluate(`document.querySelector('${selector}').getAttribute('transform')`),moved);
 console.log(JSON.stringify({status:'PASS',drawing:drawing.id,review,details,screenshot:'/tmp/aspen-pfd-boundary-labels.png',nativePicker:'not exercised'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
