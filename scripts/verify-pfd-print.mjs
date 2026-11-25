// Read-only browser and A3 PDF checks against a local saved drawing.
import {spawn,execFileSync} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {resolve,join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190').replace(/\/$/,'');
const requestedId=process.env.ASPEN_PRINT_DRAWING_ID, output=process.env.ASPEN_PRINT_OUTPUT;if(!process.env.ASPEN_TEST_URL||!requestedId||!output?.startsWith('/tmp/')||!['127.0.0.1','localhost'].includes(new URL(origin).hostname))throw Error('需显式指定本机服务、图纸 ID 和 /tmp/ 下的新 PDF 文件');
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
 await waitFor(()=>evaluate("!!document.querySelector('input[type=file]')"));await evaluate("window.confirm=()=>true");


 const id=requestedId,data=await api(`/api/assets/drawing/${id}?branch_model=1`),name=data.name,book=data.snapshot.drawing_book;
 assert.equal(book.sheets.length,1,'本测试目前只覆盖单页图册');const sheet=book.sheets[0],streams=sheet.snapshot.case.streams,expectedNote=sheet.description||'';
 await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);const state=await waitFor(()=>evaluate(`[...document.querySelectorAll('button')].some(e=>e.textContent==='确认替换')?'confirm':document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}?'opened':null`));if(state==='confirm')await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));
 await click('图册与图签');await waitFor(()=>evaluate("document.querySelectorAll('.book-page [data-ready=\"true\"]').length===1"),60000);await sleep(800);
 for(const stream of streams.filter(x=>x.tag)){const selector=`.book-preview [data-cell-id="stream:${stream.id}"]`;assert.ok(await evaluate(`document.querySelector(${JSON.stringify(selector)})?.textContent.includes(${JSON.stringify(stream.tag)})`),`图册缺少物流号 ${stream.id}`)}
 await evaluate("window.__printCalled=false;window.__printAlert=null;window.print=()=>{window.__printCalled=true};window.alert=s=>{window.__printAlert=String(s)}");
 async function attempt(){await evaluate('window.__printCalled=false;window.__printAlert=null');await click('打印图册 / 保存 PDF');return waitFor(()=>evaluate("window.__printCalled?{called:true}:window.__printAlert?{called:false,alert:window.__printAlert}:null"))}
 assert.deepEqual(await attempt(),{called:true});assert.equal(await evaluate("document.querySelectorAll('[data-print-preflight]').length"),0,'打印预检残留节点');
 const pdf=await page.send('Page.printToPDF',{printBackground:true,preferCSSPageSize:true});await writeFile(output,Buffer.from(pdf.data,'base64'),{flag:'wx'});
 const info=execFileSync('pdfinfo',[output],{encoding:'utf8'}),raw=execFileSync('pdftotext',['-raw',output,'-'],{encoding:'utf8'}),normalized=x=>x.replace(/\s+/g,'');assert.match(info,/Pages:\s+1\b/);assert.match(info,/Page size:.*A3/);for(const stream of streams.filter(x=>x.tag))assert.ok(normalized(raw).includes(normalized(stream.tag)),`PDF 缺少物流号 ${stream.id}`);if(expectedNote)assert.ok(normalized(raw).includes(normalized(expectedNote)),'PDF 未完整保留图纸说明');
 await evaluate("(()=>{const first=document.querySelector('.book-page'),clone=first.cloneNode(true);clone.dataset.testSecondPage='1';first.parentNode.append(clone)})()");assert.deepEqual(await attempt(),{called:true});
 const twoOutput=output.replace(/\.pdf$/i,'')+'-two-pages.pdf';const twoPdf=await page.send('Page.printToPDF',{printBackground:true,preferCSSPageSize:true});await writeFile(twoOutput,Buffer.from(twoPdf.data,'base64'),{flag:'wx'});
 assert.match(execFileSync('pdfinfo',[twoOutput],{encoding:'utf8'}),/Pages:\s+2\b/);for(let p=1;p<=2;p++){const pageText=execFileSync('pdftotext',['-f',String(p),'-l',String(p),'-raw',twoOutput,'-'],{encoding:'utf8'});for(const stream of streams.filter(x=>x.tag))assert.ok(normalized(pageText).includes(normalized(stream.tag)),`第 ${p} 页 PDF 缺少物流号 ${stream.id}`)}await evaluate("document.querySelector('[data-test-second-page]').remove()");
 await evaluate("(()=>{const e=document.querySelector('.book-preview .sheet-notes span');window.__originalNote=e.textContent;e.textContent='测试长说明'.repeat(400)})()");let failure=await attempt();assert.equal(failure.called,false);assert.match(failure.alert,/第 1 页.*超出/);assert.equal(await evaluate("document.querySelectorAll('[data-print-preflight]').length"),0);
 await evaluate("(()=>{document.querySelector('.book-preview .sheet-notes span').textContent=window.__originalNote;const e=document.querySelector('.book-preview .sheet-title-main span');window.__originalTitle=e.textContent;e.textContent='超长名称'.repeat(40)})()");failure=await attempt();assert.equal(failure.called,false);assert.match(failure.alert,/超出/);
 await evaluate("(()=>{document.querySelector('.book-preview .sheet-title-main span').textContent=window.__originalTitle;const first=document.querySelector('.book-page'),clone=first.cloneNode(true);clone.dataset.testSecondPage='1';clone.querySelector('.sheet-notes span').textContent='测试长说明'.repeat(400);first.parentNode.append(clone)})()");failure=await attempt();assert.equal(failure.called,false);assert.match(failure.alert,/第 2 页.*超出/);await evaluate("document.querySelector('[data-test-second-page]').remove()");
 await page.send('Emulation.setDeviceMetricsOverride',{width:900,height:900,deviceScaleFactor:1,mobile:false});await sleep(700);assert.deepEqual(await attempt(),{called:true});
 const narrowOutput=output.replace(/\.pdf$/i,'')+'-narrow.pdf';const narrowPdf=await page.send('Page.printToPDF',{printBackground:true,preferCSSPageSize:true});await writeFile(narrowOutput,Buffer.from(narrowPdf.data,'base64'),{flag:'wx'});
 const narrowRaw=execFileSync('pdftotext',['-raw',narrowOutput,'-'],{encoding:'utf8'});for(const stream of streams.filter(x=>x.tag))assert.ok(normalized(narrowRaw).includes(normalized(stream.tag)),`窄窗口 PDF 缺少物流号 ${stream.id}`);if(expectedNote)assert.ok(normalized(narrowRaw).includes(normalized(expectedNote)),'窄窗口 PDF 未完整保留图纸说明');
 assert.equal((await api(`/api/assets/drawing/${id}?branch_model=1`)).version,data.version);
 console.log(JSON.stringify({status:'PASS',version:data.version,streams:streams.length,numbered:streams.filter(s=>s.tag).length,noteComplete:true,a3Pdf:true,twoPagePdf:true,longNoteBlocked:true,longTitleBlocked:true,secondPageBlocked:true,narrowViewport:true,nativeDialog:'not exercised',output}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
