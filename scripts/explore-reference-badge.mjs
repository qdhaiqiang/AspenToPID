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
 await evaluate("(()=>{const f=window.fetch.bind(window);window.fetch=async(...args)=>{const r=await f(...args);if(String(args[0]).includes('/api/pfd/layout-review')){window.__referenceSpec=JSON.parse(args[1].body);window.__referenceReport=await r.clone().json()}return r}})()");
 await evaluate("[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled)?.click()");
 const review=await waitFor(()=>evaluate("[...document.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('检查失败')||t.includes('未完成布局检查')||t.includes('请重新检查'))"),60000);
 const details=await evaluate("document.querySelector('.pfd-review')?.innerText");const report=await evaluate('window.__referenceReport');
 const spec=await evaluate('window.__referenceSpec'),towerBox=spec.nodes.find(n=>n.id==='unit:T-101')?.bbox,towerPosition=saved.snapshot.positions['unit:T-101'];
 assert.ok(towerBox&&towerPosition);const dx=towerPosition.x-towerBox[0],dy=towerPosition.y-towerBox[1];
 for(const [id,vertices] of Object.entries(saved.snapshot.routes)){
   const points=spec.edges.find(e=>e.id===id)?.points?.map(([x,y])=>({x:x+dx,y:y+dy}));assert.ok(points?.length>=2,`${id} 未绘制`);
   for(const v of vertices)assert.ok(points.slice(1).some((b,i)=>{const a=points[i],x=b.x-a.x,y=b.y-a.y,len=x*x+y*y,t=Math.max(0,Math.min(1,((v.x-a.x)*x+(v.y-a.y)*y)/(len||1)));return Math.hypot(v.x-a.x-t*x,v.y-a.y-t*y)<1}),`${id} 未经过指定折点`);
 }

 const summarize=r=>Object.fromEntries([...new Set((r.findings||[]).map(x=>x.code))].map(code=>[code,r.findings.filter(x=>x.code===code).length]));
 console.log('BASELINE',JSON.stringify(summarize(report)),JSON.stringify(report.findings.filter(f=>f.code==='LABEL_BOX')));
 await click('展开模型树');await waitFor(()=>evaluate("!![...document.querySelectorAll('button.tree-item')].find(b=>b.querySelector('small')?.textContent==='S-106')"));
 await evaluate("[...document.querySelectorAll('button.tree-item')].find(b=>b.querySelector('small')?.textContent==='S-106').click()");
 for(let i=0;i<3;i++){
   await waitFor(()=>evaluate("[...document.querySelectorAll('button')].some(b=>b.textContent==='编号框沿线前移'&&!b.disabled)"));await click('编号框沿线前移');await sleep(1500);
   await evaluate("window.__referenceReport=null;[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled)?.click()");
   const r=await waitFor(()=>evaluate('window.__referenceReport'),60000);console.log('SHIFT',i+1,JSON.stringify(summarize(r)),JSON.stringify(r.findings.filter(f=>f.code==='LABEL_BOX')));
 }
 console.log(JSON.stringify({status:'EXPLORATION_COMPLETE',mode:'unreviewed reference badge placement exploration',drawing:drawing.id,sourceUnmodified:true}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
