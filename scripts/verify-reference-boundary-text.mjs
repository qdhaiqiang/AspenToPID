// Browser verification of a separate unreviewed reference-layout drawing book.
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
 await evaluate("window.confirm=()=>true");console.log("e2e: importing reference PFD");
 const sourcePath=resolve(process.argv[2]||'');if(!process.argv[2])throw Error('请传入参考布局图册 JSON 路径');
 const source=await readFile(sourcePath),book=JSON.parse(source).book,model=book.sheets[0].snapshot.case;assert.equal(model.units.length,9);assert.equal(model.streams.length,31);
 await click('图册与图签');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.includes('导入图册文件'))?.querySelector('input[type=file]')"));
 await evaluate("[...document.querySelectorAll('label')].find(e=>e.textContent.includes('导入图册文件')).querySelector('input').id='reference-book-test-input'");
 const doc=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'#reference-book-test-input'});await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[sourcePath]});
 await waitFor(()=>evaluate("document.body.innerText.includes('已导入图册；保存后创建新图纸')"),60000);
 assert.equal(await evaluate("document.querySelector('select[aria-label=\"选择内置案例\"]')?.value"),'', '导入图册后仍显示之前的内置案例');
 await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 const name=`间歇参考布局草稿验证 ${Date.now()}`;
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const drawing=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 const saved=await api(`/api/assets/drawing/${drawing.id}/versions/1`);assert.deepEqual(saved.snapshot.case,model);assert.deepEqual(saved.snapshot.positions,book.sheets[0].snapshot.positions);assert.deepEqual(saved.snapshot.routes,book.sheets[0].snapshot.routes);assert.deepEqual(saved.snapshot.annotations,book.sheets[0].snapshot.annotations);assert.equal(Object.keys(saved.snapshot.positions).length,30);
 await click('流程图');await waitFor(()=>evaluate("document.querySelectorAll('[data-cell-id^=\"unit:\"]').length===9 && document.querySelectorAll('[data-cell-id^=\"stream:\"]').length===31"),60000);
 for(const s of model.streams){const text=await evaluate(`document.querySelector('[data-cell-id="stream:${s.id}"]')?.textContent`);assert.ok(text?.includes(s.tag),`${s.id} 缺少物流号`)}
 console.log('e2e: nine units and thirty-one streams rendered');await sleep(1000);
 const labels=await evaluate(`Array.from(document.querySelectorAll('[data-cell-id^="boundary:"]')).map(n=>{const rect=e=>{const b=e.getBoundingClientRect();return {left:b.left,right:b.right,top:b.top,bottom:b.bottom}};return {id:n.getAttribute('data-cell-id'),texts:Array.from(n.querySelectorAll('text')).map(e=>({text:e.textContent,box:rect(e)})),outline:rect(n.querySelector('path'))}})`);
 await writeFile('/tmp/aspen-boundary-text-bounds.json',JSON.stringify(labels,null,2));
 for(const b of labels){assert.equal(b.texts.length,3,`${b.id} 边界文字数量异常`);const [material,destination,scope]=b.texts,o=b.outline;
   assert.ok(destination.box.right<=o.right+1 && destination.box.left>=o.left-1 && destination.box.top>=o.top-1 && destination.box.bottom<=o.bottom+1,`${b.id} 来源/去向超出边界符号`);
   assert.ok(scope.box.right<=o.right+1 && scope.box.left>=o.left-1 && scope.box.top>=o.top-1 && scope.box.bottom<=o.bottom+1,`${b.id} 界区超出边界符号`);
   assert.ok(destination.box.bottom<=scope.box.top+1,`${b.id} 来源/去向与界区重叠`);
 }console.log('BOUNDARY-TEXT',JSON.stringify({boundaries:labels.length,inside:true,nonOverlapping:true}));

 await evaluate("(()=>{const f=window.fetch.bind(window);window.fetch=async(...args)=>{const r=await f(...args);if(String(args[0]).includes('/api/pfd/layout-review')){window.__referenceSpec=JSON.parse(args[1].body);window.__referenceReport=await r.clone().json()}return r}})()");
 await evaluate("[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled)?.click()");
 const review=await waitFor(()=>evaluate("[...document.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('检查失败')||t.includes('未完成布局检查')||t.includes('请重新检查'))"),60000);
 const details=await evaluate("document.querySelector('.pfd-review')?.innerText");const report=await evaluate('window.__referenceReport');
 if(process.env.ASPEN_REQUIRE_NO_FALLBACK==='1'){
   const warning=await evaluate("(()=>{const e=document.querySelector('.pfd-review .route-warning');return e?.hidden?'':e?.textContent})()");
   assert.equal(warning,'',`走线仍有回退：${warning}`);
 }
 const spec=await evaluate('window.__referenceSpec'),towerBox=spec.nodes.find(n=>n.id==='unit:T-101')?.bbox,towerPosition=saved.snapshot.positions['unit:T-101'];
 assert.ok(towerBox&&towerPosition);const dx=towerPosition.x-towerBox[0],dy=towerPosition.y-towerBox[1];
 for(const [id,vertices] of Object.entries(saved.snapshot.routes)){
   const points=spec.edges.find(e=>e.id===id)?.points?.map(([x,y])=>({x:x+dx,y:y+dy}));assert.ok(points?.length>=2,`${id} 未绘制`);
   for(const v of vertices)assert.ok(points.slice(1).some((b,i)=>{const a=points[i],x=b.x-a.x,y=b.y-a.y,len=x*x+y*y,t=Math.max(0,Math.min(1,((v.x-a.x)*x+(v.y-a.y)*y)/(len||1)));return Math.hypot(v.x-a.x-t*x,v.y-a.y-t*y)<1}),`${id} 未经过指定折点`);
 }
 console.log('REVIEW-SUMMARY',JSON.stringify((report?.findings||report?.issues||[]).reduce((a,x)=>(a[x.code]=(a[x.code]||0)+1,a),{})));
 if(process.env.ASPEN_REVIEW_DUMP)await writeFile(process.env.ASPEN_REVIEW_DUMP,JSON.stringify({report,spec:await evaluate('window.__referenceSpec')},null,2));
 if(process.env.ASPEN_LABEL_ASSOCIATION_TEST){
   assert.equal(report.metrics.label_association_checked,true,'服务未确认名称归属检查');
   const associated=new Set(report.findings.filter(f=>f.code==='LABEL_WRONG_LINE_PROXIMITY').map(f=>f.objects.slice(1).join('|')));
   for(const pair of ['stream:S-109|stream:S-120','stream:S-120|stream:S-119'])
     assert.equal(associated.has(pair),process.env.ASPEN_LABEL_ASSOCIATION_TEST==='before',`名称归属检查不符合预期：${pair}`);
   if(process.env.ASPEN_LABEL_ASSOCIATION_TEST==='clear')
     assert.equal(associated.size,0,'已调整的参考图仍有名称归属提示');
   await evaluate(`(()=>{const f=window.fetch;window.__labelOld=false;window.fetch=async(...args)=>{const r=await f(...args);if(window.__labelOld&&String(args[0]).includes('/api/pfd/layout-review')){const body=await r.clone().json();delete body.metrics.label_association_checked;return new Response(JSON.stringify(body),{status:r.status,headers:{'Content-Type':'application/json'}})}return r}})()`);
   await evaluate("window.__labelOld=true;document.querySelector('.pfd-review > button').click()");
   await waitFor(()=>evaluate("document.querySelector('.pfd-review [role=status]:not(.route-warning)')?.textContent.includes('未确认物流名称归属检查')"),60000);
   await evaluate('window.__labelOld=false');
   console.log('LABEL-ASSOCIATION: actual owner and neighboring stream checked; old service rejected');
 }
 if(process.env.ASPEN_REVIEW_WIDTH_TEST==='1'){
   assert.equal((await evaluate('window.__referenceSpec.canvas.intended_width_mm')),420);
   assert.equal(report.findings.find(f=>f.code==='TEXT_TOO_SMALL')?.severity,'ERROR');
   assert.ok((await evaluate("document.querySelector('.pfd-review .review-size-advice')?.textContent"))?.includes('达到 5 pt'));
   const setWidth=value=>evaluate(`(()=>{const e=document.querySelector('.pfd-review .review-width input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(value)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
   await setWidth('1000');assert.ok((await evaluate("document.querySelector('.pfd-review [role=status]:not(.route-warning)')?.textContent"))?.includes('检查依据已变更'));
   await evaluate("window.__referenceReport=null;document.querySelector('.pfd-review button').click()");
   const large=await waitFor(()=>evaluate('window.__referenceReport'),60000);assert.equal(await evaluate('window.__referenceSpec.canvas.intended_width_mm'),1000);
   assert.equal(large.findings.find(f=>f.code==='TEXT_TOO_SMALL')?.severity,'WARN');
   await waitFor(()=>evaluate("document.querySelector('.pfd-review .review-size-advice')?.textContent.includes('达到 5 pt')"));
   await setWidth('0');await evaluate("window.__referenceReport=null;document.querySelector('.pfd-review button').click()");
   await waitFor(()=>evaluate("document.querySelector('.pfd-review [role=status]:not(.route-warning)')?.textContent.includes('10 至 5000')"));assert.equal(await evaluate('window.__referenceReport'),null);
   await setWidth('420');await evaluate("window.__referenceReport=null;document.querySelector('.pfd-review button').click()");
   const restored=await waitFor(()=>evaluate('window.__referenceReport'),60000);assert.equal(restored.findings.find(f=>f.code==='TEXT_TOO_SMALL')?.severity,'ERROR');
   console.log('REVIEW-WIDTH: 420 mm default, 1000 mm conditional estimate, invalid input rejected, 420 mm restored');
 }
await evaluate("document.querySelector('.pfd-review').style.display='none'");
 if(process.env.ASPEN_CAPTURE_FULL_SHEET==='1'){await click('整页显示');await waitFor(()=>evaluate("!!document.querySelector('.canvas-frame.fit-sheet')"));await sleep(1200)}
 const screenshotPath=process.env.ASPEN_SCREENSHOT||'/tmp/aspen-reference-book-v6.png';
 await sleep(500);
 const scale=Number(process.env.ASPEN_SCREENSHOT_SCALE||1);
 const clip=scale>1?await evaluate(`(()=>{const r=document.querySelector('.pfd-sheet-stage > .drawing-sheet').getBoundingClientRect();return {x:r.x,y:r.y,width:r.width,height:r.height,scale:${scale}}})()`):undefined;
 const screenshot=await page.send('Page.captureScreenshot',{format:'png',...(clip?{clip}:{})});await writeFile(screenshotPath,Buffer.from(screenshot.data,'base64'));
 const selector='[data-cell-id=\"unit:T-101\"]';const initial=await evaluate(`document.querySelector('${selector}').getAttribute('transform')`);
 const box=await evaluate(`(()=>{const r=document.querySelector('${selector}').getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height*.4}})()`);
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:box.x,y:box.y});await page.send('Input.dispatchMouseEvent',{type:'mousePressed',x:box.x,y:box.y,button:'left',buttons:1,clickCount:1});
 for(let i=1;i<=8;i++)await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:box.x+25*i/8,y:box.y+10*i/8,button:'left',buttons:1});
 await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:box.x+25,y:box.y+10,button:'left',buttons:0,clickCount:1});await sleep(500);
 const moved=await evaluate(`document.querySelector('${selector}').getAttribute('transform')`);assert.notEqual(moved,initial,'塔未能拖动');await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===2);
 const v2=await api(`/api/assets/drawing/${drawing.id}/versions/2`);assert.deepEqual(v2.snapshot.case,model);assert.deepEqual(v2.snapshot.routes,book.sheets[0].snapshot.routes);assert.deepEqual(v2.snapshot.annotations,book.sheets[0].snapshot.annotations);assert.ok(v2.snapshot.positions['unit:T-101']);
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));
 await click('流程图');await waitFor(()=>evaluate("document.querySelectorAll('[data-cell-id^=\"stream:\"]').length===31"),60000);assert.equal(await evaluate(`document.querySelector('${selector}').getAttribute('transform')`),moved);
 console.log(JSON.stringify({status:'PASS',drawing:drawing.id,units:9,streams:31,versions:[1,2],review,details,screenshot:screenshotPath,bookInput:'CDP file control',engineeringApproval:'not performed'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
