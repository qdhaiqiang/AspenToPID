// Browser verification of a separate unreviewed reference-layout drawing book.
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
 await evaluate("window.confirm=()=>true;window.__remoteAttempt=false;const fetch0=window.fetch.bind(window);window.fetch=(...args)=>{if(String(args[0]).includes('/api/ai/bulk-proposal')){window.__remoteAttempt=true;throw Error('真实参考图禁止发送模型')}return fetch0(...args)}");console.log("e2e: importing reference PFD");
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

 await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"unit:V-101\"]') && !!document.querySelector('[data-cell-id=\"unit:E-101\"]')"));
 const transform=id=>evaluate(`document.querySelector(${JSON.stringify(`[data-cell-id="unit:${id}"]`)}).getAttribute('transform')`);
 const pos=t=>{const m=/translate\(\s*(-?[0-9.]+)[, ]+\s*(-?[0-9.]+)\s*\)/.exec(t||'');assert.ok(m);return [+m[1],+m[2]]};
 const beforeV=await transform('V-101'),beforeE=await transform('E-101');assert.notEqual(pos(beforeV)[0],pos(beforeE)[0]);
 await click('展开模型树');await waitFor(()=>evaluate("!!document.querySelector('input[aria-label=\"批量选择 粗二醇批次进料缓冲罐\"]')"));
 const choose=label=>evaluate(`document.querySelector(${JSON.stringify(`input[aria-label="批量选择 ${label}"]`)}).click()`);
 await choose('粗二醇批次进料缓冲罐');await choose('降膜再沸器');
 await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.includes('AI 自然语言改图')).click()");await waitFor(()=>evaluate("!!document.querySelector('#proposal-command')"));
 const propose=async()=>{await evaluate("(()=>{const e=document.querySelector('#proposal-command');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(e,'把选中的设备整体向右移动 50');e.dispatchEvent(new Event('input',{bubbles:true}))})()");await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='本地生成提案'&&!b.disabled)"));await click('本地生成提案');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='确认应用到草稿') && document.querySelectorAll('.proposal-ghost rect').length===2"));};
 await propose();assert.equal(await transform('E-101'),beforeE);assert.equal(await transform('V-101'),beforeV);
 await writeFile('/tmp/aspen-reference-bulk-translate-preview.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
 await choose('降膜再沸器');await click('确认应用到草稿');await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('数据或位置已变化')"));assert.equal(await transform('E-101'),beforeE);
 await choose('降膜再沸器');await propose();await click('确认应用到草稿');await waitFor(()=>evaluate("document.querySelector('.chat-section')?.innerText.includes('设备排列已应用')"));
 const afterE=await transform('E-101'),afterV=await transform('V-101');assert.deepEqual(pos(afterE),[pos(beforeE)[0]+50,pos(beforeE)[1]]);assert.deepEqual(pos(afterV),[pos(beforeV)[0]+50,pos(beforeV)[1]]);
 await click('绘图编辑');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='撤销'&&!b.disabled)"));await click('撤销');await waitFor(async()=>(await transform('E-101'))===beforeE);
 await click('重做');await waitFor(async()=>(await transform('E-101'))===afterE);await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===2);
 const v2=await api(`/api/assets/drawing/${drawing.id}/versions/2`);assert.equal(await evaluate('window.__remoteAttempt'),false);assert.deepEqual(await readFile(sourcePath),source);assert.deepEqual(v2.snapshot.case,saved.snapshot.case);assert.deepEqual(v2.snapshot.routes,saved.snapshot.routes);assert.deepEqual(v2.snapshot.annotations,saved.snapshot.annotations);
 await evaluate("(()=>{const f=window.fetch.bind(window);window.fetch=async(...args)=>{const r=await f(...args);if(String(args[0]).includes('/api/pfd/layout-review')){window.__bulkSpec=JSON.parse(args[1].body);window.__bulkReport=await r.clone().json()}return r}})()");
 await sleep(2500);await waitFor(()=>evaluate("!![...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled)"));
 await evaluate("[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled).click()");await sleep(300);
 const review=await waitFor(()=>evaluate("[...document.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('未完成布局检查')||t.includes('检查失败')||t.includes('请重新检查'))"),60000);
 assert.ok(review.includes('检查完成'),`布局检查没有完成：${review}`);
 const report=await evaluate('window.__bulkReport');await writeFile('/tmp/aspen-reference-bulk-translate-review.json',JSON.stringify({report,spec:await evaluate('window.__bulkSpec')},null,2));console.log('FINDINGS',JSON.stringify((report?.findings||[]).reduce((a,x)=>(a[x.code]=(a[x.code]||0)+1,a),{})));
 await evaluate("document.querySelector('.pfd-review').style.display='none'");await click('整页显示');await sleep(1000);await writeFile('/tmp/aspen-reference-bulk-translate-edit.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));await click('流程图');await waitFor(async()=>(await transform('E-101'))===afterE);
 console.log(JSON.stringify({status:'PASS',drawing:drawing.id,units:9,streams:31,versions:[1,2],caseAndRoutesUnchanged:true,staleSelectionRejected:true,undoRedo:true,reopened:true,review,screenshot:'/tmp/aspen-reference-bulk-translate-edit.png',engineeringApproval:'not performed'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
