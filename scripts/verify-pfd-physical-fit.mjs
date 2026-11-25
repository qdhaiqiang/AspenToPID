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
 const inputPath=resolve(process.argv[2]||'');if(!process.argv[2])throw Error('请传入紧凑参考布局图册 JSON 路径');
 const fixture=JSON.parse(await readFile(inputPath)),snapshot=fixture.book.sheets[0].snapshot;
 for(const point of Object.values(snapshot.positions))point.x=Number((42+(point.x-42)*0.9).toFixed(3));
 for(const route of Object.values(snapshot.routes))for(const point of route)point.x=Number((42+(point.x-42)*0.9).toFixed(3));
 const sourcePath=join(dir,'physical-fit-fixture.json');await writeFile(sourcePath,JSON.stringify(fixture));
 const source=await readFile(sourcePath),book=JSON.parse(source).book,model=book.sheets[0].snapshot.case;assert.equal(model.units.length,9);assert.equal(model.streams.length,31);
 await click('图册与图签');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.includes('导入图册文件'))?.querySelector('input[type=file]')"));
 await evaluate("[...document.querySelectorAll('label')].find(e=>e.textContent.includes('导入图册文件')).querySelector('input').id='reference-book-test-input'");
 const doc=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'#reference-book-test-input'});await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[sourcePath]});
 await waitFor(()=>evaluate("document.body.innerText.includes('已导入图册；保存后创建新的图纸版本')"),60000);
 assert.equal(await evaluate("document.querySelector('select[aria-label=\"选择内置案例\"]')?.value"),'', '导入图册后仍显示之前的内置案例');
 await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 const name=`间歇参考布局草稿验证 ${Date.now()}`;
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const drawing=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 const saved=await api(`/api/assets/drawing/${drawing.id}/versions/1`);assert.deepEqual(saved.snapshot.case,model);assert.deepEqual(saved.snapshot.positions,book.sheets[0].snapshot.positions);assert.deepEqual(saved.snapshot.routes,book.sheets[0].snapshot.routes);assert.equal(Object.keys(saved.snapshot.positions).length,30);
 await click('流程图');await waitFor(()=>evaluate("document.querySelectorAll('[data-cell-id^=\"unit:\"]').length===9 && document.querySelectorAll('[data-cell-id^=\"stream:\"]').length===31"),60000);
 for(const s of model.streams){const text=await evaluate(`document.querySelector('[data-cell-id="stream:${s.id}"]')?.textContent`);assert.ok(text?.includes(s.tag),`${s.id} 缺少物流号`)}
 console.log('e2e: nine units and thirty-one streams rendered');await sleep(1000);

 await click('展开布局检查');await waitFor(()=>evaluate("document.querySelector('.review-height input')?.offsetParent!==null"));
 await evaluate(`(()=>{const f=window.fetch.bind(window);window.__fitCount=0;window.__fitOld=false;window.fetch=async(...args)=>{const r=await f(...args);if(!String(args[0]).includes('/api/pfd/layout-review'))return r;window.__fitCount++;window.__fitSpec=JSON.parse(args[1].body);const body=await r.clone().json();window.__fitReport=body;if(window.__fitOld){delete body.metrics.effective_content_width_mm;delete body.metrics.requested_content_height_mm;return new Response(JSON.stringify(body),{status:r.status,headers:{'Content-Type':'application/json'}})}return r}})()`);
 const run=async()=>{await evaluate("window.__fitReport=null;document.querySelector('.pfd-review > button').click()");return waitFor(()=>evaluate('window.__fitReport'),60000)};
 const initial=await run();assert.equal(initial.findings.some(f=>f.code==='TEXT_TOO_SMALL'),false,'仅宽度基线应显示缩窄后的结果');
 const setHeight=v=>evaluate(`(()=>{const e=document.querySelector('.review-height input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(v)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await setHeight('297');await waitFor(()=>evaluate("document.querySelector('.pfd-review [role=status]:not(.route-warning)').textContent.includes('依据已变更')"));
 const fitted=await run(),spec=await evaluate('window.__fitSpec');assert.equal(spec.canvas.intended_width_mm,420);assert.equal(spec.canvas.intended_height_mm,297);
 const expected=Math.min(420,297*spec.canvas.width/spec.canvas.height);assert.ok(Math.abs(fitted.metrics.effective_content_width_mm-expected)<1e-6);assert.ok(expected<420);assert.ok(fitted.findings.some(f=>f.code==='TEXT_TOO_SMALL'));
 await waitFor(()=>evaluate("document.querySelector('.review-scope').parentElement.textContent.includes('内容高度')"));
 assert.ok((await evaluate("document.querySelector('.review-size-advice').textContent")).includes('内容高度'));
 await evaluate('window.__fitOld=true');await run();await waitFor(()=>evaluate("document.querySelector('.pfd-review [role=status]:not(.route-warning)').textContent.includes('未确认高度约束')"));
 await evaluate('window.__fitOld=false');const count=await evaluate('window.__fitCount');await setHeight('0');await evaluate("document.querySelector('.pfd-review > button').click()");
 await waitFor(()=>evaluate("document.querySelector('.pfd-review [role=status]:not(.route-warning)').textContent.includes('高度须在 10 至 5000')"));assert.equal(await evaluate('window.__fitCount'),count);
 assert.deepEqual((await api(`/api/assets/drawing/${drawing.id}/versions/1`)).snapshot.case,model);
 console.log(JSON.stringify({status:'PASS',widthOnlyTextWarning:false,heightBoundTextWarning:true,requested:[420,297],effectiveWidth:expected,legacyResponseRejected:true,invalidHeightRejected:true,modelUnchanged:true}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
