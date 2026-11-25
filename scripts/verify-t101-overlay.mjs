// Isolated real-run browser verification. Supply an authorized raw run JSON as argv[2].
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {resolve,join} from 'node:path';
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190').replace(/\/$/,'');
if(process.env.ASPEN_TEST_ALLOW_WRITES!=='1'||!process.env.ASPEN_TEST_URL||new URL(origin).port==='3188'||!['127.0.0.1','localhost'].includes(new URL(origin).hostname))throw Error('须显式指定允许写入的本机隔离服务');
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
 await evaluate("window.confirm=()=>true;const f=window.fetch.bind(window);window.fetch=(...a)=>{if(String(a[0]).includes('/api/ai/')&&!String(a[0]).includes('/api/ai/status'))throw Error('真实运行不发送模型');return f(...a)}");
 assert.equal(await evaluate("[...document.querySelectorAll('button')].some(b=>b.textContent==='补充物流编号及名称')"),false,'合成演示不应显示 T101 映射入口');console.log("e2e: importing real T101CONT run JSON");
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

 const overlayPath=resolve(process.argv[3]||'');if(!process.argv[3])throw Error('请提供运行映射 JSON');
 const overlayBytes=await readFile(overlayPath),overlay=JSON.parse(overlayBytes);let mismatch=structuredClone(overlay);mismatch.stream_mapping['103'].values.mass_flow_kg_h++;
 const invalidPath=join(dir,'mismatch.json');await writeFile(invalidPath,JSON.stringify(mismatch));
 await click('流程图');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='补充物流编号及名称')"));
 assert.ok(await evaluate("document.body.innerText.includes('物流编号待填写')"));await click('补充物流编号及名称');
 await waitFor(()=>evaluate("document.querySelector('#t101-overlay-section')?.open===true && !document.querySelector('.feature-page:has(#t101-overlay-section)').hidden"));
 assert.equal(await evaluate("document.querySelector('#t101-overlay-section')?.innerText.includes('映射摘要')"),false,'原始运行摘要被误认为物流号映射摘要');
 assert.equal(await evaluate("[...document.querySelectorAll('#t101-overlay-section button')].some(b=>b.textContent==='检查映射归档')"),false,'未导入映射时不应出现映射归档入口');
 assert.deepEqual((await api(`/api/assets/drawing/${drawing.id}/versions/1`)).snapshot.case,model);
 await writeFile('/tmp/aspen-t101-mapping-entry.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
 await evaluate("(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.includes('主要物料名称')).querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,'己二醇');e.dispatchEvent(new Event('input',{bubbles:true}))})()");
 await evaluate("[...document.querySelectorAll('label')].find(e=>e.textContent.includes('选择运行映射 JSON')).querySelector('input').id='overlay-test'");
 const findInput=async()=>{const d=await page.send('DOM.getDocument');return (await page.send('DOM.querySelector',{nodeId:d.root.nodeId,selector:'#overlay-test'})).nodeId};
 await page.send('DOM.setFileInputFiles',{nodeId:await findInput(),files:[invalidPath]});
 await waitFor(()=>evaluate("document.body.innerText.includes('工况或组成与当前模型不一致')"));assert.equal((await api(`/api/assets/drawing/${drawing.id}`)).version,1);
 await page.send('DOM.setFileInputFiles',{nodeId:await findInput(),files:[overlayPath]});
 await waitFor(()=>evaluate("document.body.innerText.includes('确认应用物流号映射')"));
 const preview=await evaluate("[...document.querySelectorAll('details')].find(e=>e.querySelector('summary')?.textContent.includes('导入 T101 物流号映射')).innerText");
 for(const text of ['FEED','103','DIST','109','BOTTOM','111','含己二醇进料','保存版本后将核对并归档'])assert.ok(preview.includes(text),text+' not shown: '+preview);
 await evaluate("[...document.querySelectorAll('summary')].find(s=>s.textContent.includes('导入 T101 物流号映射')).scrollIntoView({block:'start'})");await sleep(200);await writeFile('/tmp/aspen-overlay-preview.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
 assert.deepEqual((await api(`/api/assets/drawing/${drawing.id}/versions/1`)).snapshot.case,model);
 const setMaterial=async value=>evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.includes('主要物料名称')).querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(value)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await setMaterial('己二醇X');await waitFor(()=>evaluate("!document.body.innerText.includes('确认应用物流号映射')"));await setMaterial('己二醇');
 await page.send('DOM.setFileInputFiles',{nodeId:await findInput(),files:[overlayPath]});await waitFor(()=>evaluate("document.body.innerText.includes('确认应用物流号映射')"));
 await click('确认应用物流号映射');await waitFor(()=>evaluate("document.body.innerText.includes('映射已应用到草稿')"));
 await click('流程图');await waitFor(()=>evaluate("document.querySelector('[data-cell-id=\"stream:FEED\"]')?.textContent.includes('103')"));
 assert.equal(await evaluate("[...document.querySelectorAll('button')].some(b=>b.textContent==='补充物流编号及名称')"),false,'映射完成后入口不应继续提示缺编号');
 for(const [id,tag,name] of [['FEED','103','含己二醇进料'],['DIST','109','含己二醇馏出液'],['BOTTOM','111','含己二醇塔底液']])assert.ok(await evaluate(`document.querySelector('[data-cell-id="stream:${id}"]')?.textContent.includes(${JSON.stringify(tag)}) && document.querySelector('[data-cell-id="stream:${id}"]')?.textContent.includes(${JSON.stringify(name)})`));
 await click('绘图编辑');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='撤销'&&!b.disabled)"));await click('撤销');await waitFor(()=>evaluate("!document.querySelector('[data-cell-id=\"stream:FEED\"]')?.textContent.includes('103')"));await click('重做');await waitFor(()=>evaluate("document.querySelector('[data-cell-id=\"stream:FEED\"]')?.textContent.includes('103')"));
 await evaluate(`(()=>{const f=window.fetch.bind(window);window.__overlayFail=true;window.fetch=(...a)=>window.__overlayFail&&String(a[0]).includes('/t101-overlays/')&&a[1]?.method==='POST'?Promise.resolve(new Response(JSON.stringify({error:{message:'合成归档故障'}}),{status:503,headers:{'Content-Type':'application/json'}})):f(...a)})()`);
 await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===2);const v2=await api(`/api/assets/drawing/${drawing.id}/versions/2`);
 await waitFor(()=>evaluate("document.body.innerText.includes('图纸已保存，但映射归档失败')"));
 for(const s of v2.snapshot.case.streams){const old=model.streams.find(v=>v.id===s.id);for(const k of ['from','to','temperature_k','pressure_pa_abs','mass_flow_kg_h','mass_fractions'])assert.deepEqual(s[k],old[k]);assert.ok(s.field_provenance.tag.source_reference.includes('sha256:'));}
 const archived2=await fetch(`${origin}/api/drawings/${drawing.id}/versions/2/input-sources/${pageId}/file`);assert.equal(archived2.status,200);assert.deepEqual(Buffer.from(await archived2.arrayBuffer()),source);
 const digest=createHash('sha256').update(overlayBytes).digest('hex');const overlayUrl=`${origin}/api/drawings/${drawing.id}/versions/2/t101-overlays/${pageId}/${digest}/file`;
 assert.equal((await fetch(overlayUrl)).status,404,'模拟归档失败时不应有附件');
 await click('绘图依据');await waitFor(()=>evaluate("!![...document.querySelectorAll('summary')].find(s=>s.textContent.includes('导入 T101 物流号映射'))"));
 await evaluate("(()=>{const s=[...document.querySelectorAll('summary')].find(x=>x.textContent.includes('导入 T101 物流号映射'));if(!s.parentElement.open)s.click();window.__overlayFail=false})()");
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='重试归档待保存的映射')"));await click('重试归档待保存的映射');
 const overlayResponse=await waitFor(async()=>{const r=await fetch(overlayUrl);return r.ok?r:null},30000);assert.deepEqual(Buffer.from(await overlayResponse.arrayBuffer()),overlayBytes);
 await waitFor(()=>evaluate("document.body.innerText.includes('映射原文件已归档并核对摘要')"));
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));
 await click('流程图');await waitFor(()=>evaluate("document.querySelector('[data-cell-id=\"stream:FEED\"]')?.textContent.includes('103')"));
 await writeFile('/tmp/aspen-overlay-import.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
 await click('绘图依据');await waitFor(()=>evaluate("!![...document.querySelectorAll('summary')].find(s=>s.textContent.includes('导入 T101 物流号映射'))"));await evaluate("(()=>{const s=[...document.querySelectorAll('summary')].find(s=>s.textContent.includes('导入 T101 物流号映射'));if(!s.parentElement.open)s.click()})()");
 await click('检查映射归档');await waitFor(()=>evaluate("!![...document.querySelectorAll('a')].find(a=>a.textContent==='下载已归档映射文件')"));
 await page.send('Page.enable');await page.send('Page.addScriptToEvaluateOnNewDocument',{source:`(()=>{const f=window.fetch.bind(window);window.fetch=async(...a)=>{const r=await f(...a);if(String(a[0]).includes('/api/health')){const b=await r.clone().json();delete b.features.t101_overlay_evidence;return new Response(JSON.stringify(b),{status:r.status,headers:{'Content-Type':'application/json'}})}return r}})()`});
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('绘图依据');await waitFor(()=>evaluate("!![...document.querySelectorAll('summary')].find(s=>s.textContent.includes('导入 T101 物流号映射'))"));
 await evaluate("(()=>{const s=[...document.querySelectorAll('summary')].find(s=>s.textContent.includes('导入 T101 物流号映射'));if(!s.parentElement.open)s.click()})()");
 await waitFor(()=>evaluate("document.body.innerText.includes('当前服务不支持映射文件归档')"));
 assert.equal(await evaluate("[...document.querySelectorAll('label')].find(e=>e.textContent.includes('选择运行映射 JSON')).querySelector('input').disabled"),true);
 console.log(JSON.stringify({status:'PASS',drawing:drawing.id,versions:[1,2],mismatchRejected:true,stalePreviewRejected:true,preview:true,undoRedo:true,reopened:true,rawSourceArchived:true,overlayArchived:true,archiveFailureRetried:true,downloadVisible:true,oldServiceBlocked:true,mappingEntry:true,rawDigestNotMapping:true,topologyUnchanged:true,screenshot:'/tmp/aspen-overlay-import.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
