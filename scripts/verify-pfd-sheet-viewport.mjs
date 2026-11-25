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
 const saved=await api(`/api/assets/drawing/${drawing.id}/versions/1`);assert.deepEqual(saved.snapshot.case,model);assert.deepEqual(saved.snapshot.positions,book.sheets[0].snapshot.positions);assert.deepEqual(saved.snapshot.routes,book.sheets[0].snapshot.routes);assert.equal(Object.keys(saved.snapshot.positions).length,30);
 await click('流程图');await waitFor(()=>evaluate("document.querySelectorAll('[data-cell-id^=\"unit:\"]').length===9 && document.querySelectorAll('[data-cell-id^=\"stream:\"]').length===31"),60000);
 for(const s of model.streams){const text=await evaluate(`document.querySelector('[data-cell-id="stream:${s.id}"]')?.textContent`);assert.ok(text?.includes(s.tag),`${s.id} 缺少物流号`)}
 console.log('e2e: nine units and thirty-one streams rendered');await sleep(1000);

 const measure=()=>evaluate(`(()=>{const box=e=>{const r=e.getBoundingClientRect();return {x:r.x,y:r.y,w:r.width,h:r.height}};return {frame:box(document.querySelector('.canvas-frame')),sheet:box(document.querySelector('.pfd-sheet-stage > .drawing-sheet')),footer:box(document.querySelector('.pfd-canvas-shell .sheet-footer'))}})()`);
 const initial=await measure();assert.ok(initial.sheet.h>initial.frame.h, '满宽模式应允许查看并滚动大图纸');
 const normalReview=await evaluate("(()=>{const p=document.querySelector('.pfd-review');return {collapsed:p.classList.contains('review-collapsed'),toggleVisible:!!p.querySelector('.review-toggle').offsetParent}})()");assert.deepEqual(normalReview,{collapsed:true,toggleVisible:true});
 const warningVisible=await evaluate("(()=>{const e=document.querySelector('.pfd-review .route-warning');e.hidden=false;e.textContent='测试备用走线提醒';const visible=getComputedStyle(e).display!=='none'&&e.getBoundingClientRect().height>0;e.hidden=true;e.textContent='';return visible})()");assert.equal(warningVisible,true,'收起检查面板时备用走线提醒不可被隐藏');
 await click('整页显示');await waitFor(()=>evaluate("!!document.querySelector('.canvas-frame.fit-sheet')"));await sleep(1200);
 for(const [width,height] of [[1500,1050],[1280,720],[900,900]]){
   await page.send('Emulation.setDeviceMetricsOverride',{width,height,deviceScaleFactor:1,mobile:false});await sleep(1300);const m=await measure();
   assert.ok(m.sheet.x>=m.frame.x-1 && m.sheet.y>=m.frame.y-1 && m.sheet.x+m.sheet.w<=m.frame.x+m.frame.w+1 && m.sheet.y+m.sheet.h<=m.frame.y+m.frame.h+1,JSON.stringify(m));
   assert.ok(Math.abs(m.sheet.w/m.sheet.h-1.4142)<0.01,JSON.stringify(m));
   assert.ok(m.footer.y+m.footer.h<=m.frame.y+m.frame.h+1,JSON.stringify(m));
   const graphHeight=await evaluate("document.querySelector('.sheet-body .canvas').getBoundingClientRect().height");assert.ok(graphHeight>=130,`画布太矮：${graphHeight}`);
   const visible=await evaluate(`(()=>{const c=document.querySelector('.sheet-body .canvas').getBoundingClientRect();return [...document.querySelectorAll('.sheet-body .x6-node')].filter(e=>{const r=e.getBoundingClientRect();return r.width>0 && (r.left<c.left-3||r.right>c.right+3||r.top<c.top-3||r.bottom>c.bottom+3)}).map(e=>e.getAttribute('data-cell-id'))})()`);assert.deepEqual(visible,[],`图元超出可视画布：${visible}`);
   const reviewState=await evaluate("(()=>{const panel=document.querySelector('.pfd-review'),toggle=panel.querySelector('.review-toggle');return {toggleVisible:!!toggle.offsetParent,expanded:toggle.getAttribute('aria-expanded'),checkHidden:getComputedStyle(panel.querySelector('button')).display==='none'}})()");
   assert.deepEqual(reviewState,{toggleVisible:true,expanded:'false',checkHidden:true});
   console.log('VIEWPORT',width,height,JSON.stringify(m),'graphHeight',graphHeight);
   if(width===1280){const shot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-sheet-fit-1280.png',Buffer.from(shot.data,'base64'))}
 }
 await page.send('Emulation.setDeviceMetricsOverride',{width:1500,height:1050,deviceScaleFactor:1,mobile:false});await sleep(800);
 const viewportTransform=()=>evaluate("document.querySelector('.sheet-body .x6-graph-svg-viewport')?.getAttribute('transform')");
 const beforeZoom=await viewportTransform();await evaluate("document.querySelector('[aria-label=\"放大 PFD\"]').click()");await waitFor(async()=>(await viewportTransform())!==beforeZoom);await click('适应画布');
 await click('展开布局检查');await waitFor(()=>evaluate("document.querySelector('.pfd-review .review-toggle')?.getAttribute('aria-expanded')==='true'"));
 assert.equal(await evaluate("getComputedStyle(document.querySelector('.pfd-review > button')).display!=='none'"),true);
 await evaluate("(()=>{const f=window.fetch.bind(window);window.fetch=async(...args)=>{const r=await f(...args);if(String(args[0]).includes('/api/pfd/layout-review'))window.__fitReview=await r.clone().json();return r}})()");
 await evaluate("document.querySelector('.pfd-review > button').click()");const fitReview=await waitFor(()=>evaluate('window.__fitReview'),60000);assert.equal(fitReview.metrics.requested_content_width_mm,420);assert.ok(Array.isArray(fitReview.findings));
 await click('收起布局检查');await waitFor(()=>evaluate("document.querySelector('.pfd-review .review-toggle')?.getAttribute('aria-expanded')==='false'"));
 await waitFor(()=>evaluate("[...document.querySelectorAll('.drawing-toolbar button')].some(b=>b.textContent==='满宽显示'&&!b.disabled)"));
 await click('满宽显示');await waitFor(()=>evaluate("!document.querySelector('.canvas-frame.fit-sheet')"));
 assert.ok((await measure()).sheet.h>(await measure()).frame.h);
 const current=await api(`/api/assets/drawing/${drawing.id}/versions/1`);assert.deepEqual(current.snapshot,saved.snapshot);assert.equal((await api(`/api/assets/drawing/${drawing.id}`)).version,1);
 console.log(JSON.stringify({status:'PASS',drawing:drawing.id,views:['1500x1050','1280x720','900x900'],paperRatioPreserved:true,footerVisible:true,returnToFullWidth:true,savedDrawingUnchanged:true,screenshot:'/tmp/aspen-sheet-fit-1280.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
