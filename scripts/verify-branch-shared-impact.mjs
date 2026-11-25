// Synthetic shared-book impact review; only explicitly grouped sheets may be reported.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190/').replace(/\/$/,'');
const dir=await mkdtemp(join(tmpdir(),'aspen-branch-ui-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('Timed out waiting for browser state')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;pending.set(n,{done,fail});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
async function api(path){const r=await fetch(origin+path);if(!r.ok)throw Error(`HTTP ${r.status}`);return r.json()}
let child,browser;
try{
 const prior=new Set((await api('/api/assets/drawing')).items.map(x=>x.id));
 child=spawn(chrome,['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
 const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
 browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json();const page=await cdp(target.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:1500,height:1050,deviceScaleFactor:1,mobile:false});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 const click=text=>evaluate(`[...document.querySelectorAll('button')].find(e=>e.textContent.trim()===${JSON.stringify(text)}&&!e.disabled)?.click()`);
 const openSummary=text=>evaluate(`(()=>{const e=[...document.querySelectorAll('summary')].find(x=>x.textContent.trim().startsWith(${JSON.stringify(text)}));if(e&&!e.parentElement.open)e.click()})()`);
 async function fill(section, pairs){
  await evaluate(`(()=>{const d=[...document.querySelectorAll('details')].find(e=>e.querySelector(':scope > summary')?.textContent.trim()===${JSON.stringify(section)});for(const [label,value] of ${JSON.stringify(pairs)}){const e=[...d.querySelectorAll('label')].find(l=>l.querySelector('span')?.textContent===label)?.querySelector('input,select');if(!e)throw Error('missing '+label);const proto=e.tagName==='SELECT'?HTMLSelectElement.prototype:HTMLInputElement.prototype;Object.getOwnPropertyDescriptor(proto,'value').set.call(e,value);e.dispatchEvent(new Event(e.tagName==='SELECT'?'change':'input',{bubbles:true}))}})()`);
  await sleep(150);
 }
 await waitFor(()=>evaluate("document.querySelectorAll('.x6-node[data-cell-id^=\"unit:\"]').length===5"));
 const name=`合成支路草稿 ${Date.now()}`;
 await click('图纸版本');
 await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');
 const row=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>!prior.has(x.id)));
 const before=await api(`/api/assets/drawing/${row.id}/versions/1`);
 const post=body=>({method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify(body)});
 async function postApi(path,body){const r=await fetch(origin+path,post(body));const data=await r.json();if(!r.ok)throw Error(`${r.status}: ${JSON.stringify(data)}`);return data}
 const original=before.snapshot.drawing_book.sheets[0];
 const second=structuredClone(original);second.id='synthetic-pid';second.kind='pid';second.title='合成关联 P&ID';
 const third=structuredClone(original);third.id='synthetic-other';third.title='合成独立页';
 const fourth=structuredClone(original);fourth.id='synthetic-pfd';fourth.title='合成关联 PFD';fourth.snapshot.positions['unit:column-01']={x:600,y:400};fourth.snapshot.routes['stream:feed']=[{x:90,y:80}];
 const proposed=await api(`/api/drawings/${row.id}/versions/1/pid-candidates`);
 second.snapshot.pid=proposed.pid;second.snapshot.pid.items[0].status='confirmed';second.snapshot.pid.items[0].reviewer='合成审核人';
 second.snapshot.routes['stream:feed']=[{x:1,y:2}];second.snapshot.label_offsets['stream:feed']={distance:0.5,offset:10};
 const snap=structuredClone(before.snapshot);snap.drawing_book.sheets.push(second,third,fourth);
 const sharedName=`合成支路影响 ${Date.now()}`;
 const shared=await postApi('/api/assets/drawing',{name:sharedName,snapshot:snap,shared_assignments:{[original.id]:'a','synthetic-pid':'a','synthetic-other':'b','synthetic-pfd':'a'}});
 const feedTarget=before.snapshot.case.streams.find(s=>s.id==='feed').to;
 const src={origin:'manual',source_reference:'合成依据'};
 const operations=[{action:'add-junction',junction:{id:'j1',name:'合成连接点',source:{origin:'unknown',source_reference:null},ports:[{id:'in',direction:'in'},{id:'out',direction:'out'}]}},
 {action:'reconnect',stream_id:'feed',side:'to',endpoint:{junction_id:'j1',port_id:'in'},reason:'合成重连'},
 {action:'add-stream',stream:{id:'branch-a',name:'合成物流',from:{junction_id:'j1',port_id:'out'},to:feedTarget,temperature_k:null,pressure_pa_abs:null,mass_flow_kg_h:null,mass_fractions:null,field_provenance:{name:src,from:src,to:src}}}];
 const draft=await postApi(`/api/drawings/${shared.id}/versions/1/branch-drafts`,{page_id:original.id,client_draft_id:crypto.randomUUID(),name:'共享影响草稿',events:[{kind:'apply',operations},
  {kind:'move-junction',junction_id:'j1',x:120,y:180},{kind:'set-route',stream_id:'feed',vertices:[{x:20,y:30}]},
  {kind:'set-label',stream_id:'feed',distance:0.3,offset:-20}]});
 await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(sharedName)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(sharedName)}).parentElement.parentElement.querySelector('button').click()`);
 await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(sharedName)}`));
 await click('绘图依据');await openSummary('支路临时预览');await click('刷新支路草稿列表');
 await waitFor(()=>evaluate("document.body.innerText.includes('共享影响草稿')"));await click('检查图页影响');
 await waitFor(()=>evaluate("document.body.innerText.includes('按已确认共享模型') && document.body.innerText.includes('合成关联 P&ID')"));
 const report=await api(`/api/drawings/${shared.id}/branch-drafts/${draft.id}/impact`);
 assert.deepEqual(report.affected_pages.map(x=>x.sheet_id),[original.id,'synthetic-pid','synthetic-pfd']);
 assert.equal(report.affected_pages[1].decisions_needing_review,1);assert.deepEqual(report.affected_pages[1].manual_routes,['feed']);
 assert.deepEqual(report.affected_pages[1].manual_labels,['feed']);assert.equal(report.affected_pages[1].pid_references.length,2);
 assert.deepEqual(report.junction_differences.map(x=>[x.id,x.change]),[['j1','added']]);assert.equal(report.junction_differences[0].before,null);assert.equal(report.junction_differences[0].after.name,'合成连接点');
 assert.deepEqual(report.drawing_overrides,{page_id:original.id,junction_positions:[{id:'j1',position:{x:120,y:180}}],routes:[{stream_id:'feed',vertices:[{x:20,y:30}]}],labels:[{stream_id:'feed',position:{distance:0.3,offset:-20}}]});
 const display=await evaluate("[...document.querySelectorAll('.branch-preview-panel > .branch-staged')].find(e=>e.querySelector('h4')?.textContent==='草稿图页影响（只读）').innerText");
 assert.ok(display.includes('合成关联 P&ID'));assert.ok(display.includes('已决定候选待复核 1'));assert.ok(!display.includes('合成独立页'));
 await evaluate("[...document.querySelectorAll('.branch-preview-panel > .branch-staged')].find(e=>e.querySelector('h4')?.textContent==='草稿图页影响（只读）').querySelector('details summary').click()");
 const junctionText=await evaluate("[...document.querySelectorAll('.branch-preview-panel > .branch-staged')].find(e=>e.querySelector('h4')?.textContent==='草稿图页影响（只读）').innerText");
 assert.ok(junctionText.includes('新增连接点 j1')&&junctionText.includes('合成连接点')&&junctionText.includes('in（入）')&&junctionText.includes('out（出）')&&junctionText.includes('基准：不存在'),junctionText);
 await evaluate("[...document.querySelectorAll('.branch-preview-panel > .branch-staged')].find(e=>e.querySelector('h4')?.textContent==='草稿图页影响（只读）').querySelectorAll('details summary')[1].click()");
 const overrideText=await evaluate("[...document.querySelectorAll('.branch-preview-panel > .branch-staged')].find(e=>e.querySelector('h4')?.textContent==='草稿图页影响（只读）').innerText");
 assert.ok(overrideText.includes('仅属于图页 '+original.id)&&overrideText.includes('连接点 j1：(120, 180)')&&overrideText.includes('物流 feed 折点：(20, 30)')&&overrideText.includes('沿线 0.3，偏移 -20'),overrideText);
 await click('模拟跨页应用');
 const simulation=await api(`/api/drawings/${shared.id}/branch-drafts/${draft.id}/application-preview`);
 assert.equal(simulation.history_precheck.status,'clear');assert.equal(simulation.history_precheck.complete,true);assert.deepEqual([simulation.history_precheck.checked_stream_count,simulation.history_precheck.checked_junction_count,simulation.history_precheck.checked_port_count],[1,1,2]);
 assert.equal(simulation.candidate_drawing_fields_checked,true);assert.equal(simulation.active_page_consistent,true);
 assert.equal(simulation.draft_trace.events_sha256,draft.events_sha256);assert.equal(simulation.draft_trace.candidate_sha256,draft.candidate_sha256);assert.equal(simulation.draft_trace.event_count,4);
 assert.equal(simulation.available,true);assert.ok(!('snapshot' in simulation));assert.deepEqual(simulation.affected_pages.map(x=>x.sheet_id),[original.id,'synthetic-pid','synthetic-pfd']);
 assert.ok(simulation.affected_pages.every(page=>page.layout_objects_checked===true));
 assert.equal(simulation.affected_pages[0].is_draft_page,true);assert.deepEqual(simulation.affected_pages[0].override_counts,{junction_positions:1,routes:1,labels:1});assert.equal(simulation.affected_pages[1].is_draft_page,false);
 assert.deepEqual(simulation.affected_pages[1].cleared_routes,['stream:feed']);assert.deepEqual(simulation.affected_pages[1].cleared_labels,['stream:feed']);assert.equal(simulation.affected_pages[1].decisions_needing_review,1);
 const simulationPanel="[...document.querySelectorAll('.branch-preview-panel > .branch-staged')].find(e=>e.querySelector('h4')?.textContent==='跨页应用模拟（只读）')";
 await waitFor(()=>evaluate(`${simulationPanel}?.innerText.includes('内存模拟已构造')`));const simulationText=await evaluate(`${simulationPanel}.innerText`);
 assert.ok(simulationText.includes('本图纸历史身份初核未发现冲突')&&simulationText.includes('本次新增对象：物流 1、连接点 1、端口 2'));
 assert.ok(simulationText.includes('图面对象归属已核对')&&simulationText.includes('候选字段已检查'));
 assert.ok(simulationText.includes('合成关联 P&ID')&&simulationText.includes('旧折点：stream:feed')&&simulationText.includes('已决定候选待复核 1')&&simulationText.includes('覆盖连接点 1、折点 1、标注 1')&&simulationText.includes('不代表可以正式保存'),simulationText);
 await evaluate(`${simulationPanel}.querySelector('details summary').click()`);
 const expandedSimulation=await evaluate(`${simulationPanel}.innerText`);assert.ok(expandedSimulation.includes(draft.events_sha256)&&expandedSimulation.includes(draft.candidate_sha256)&&expandedSimulation.includes('摘要不是身份认证或签署'));
 assert.ok(!simulationText.includes('合成独立页'));await evaluate(`${simulationPanel}.scrollIntoView({block:'center'})`);await sleep(300);
 const simulationShot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-branch-application-preview.png',Buffer.from(simulationShot.data,'base64'));
 const pageUrl=`/api/drawings/${shared.id}/branch-drafts/${draft.id}/application-preview/pages/`;
 const affectedPfd=await api(pageUrl+original.id);assert.equal(affectedPfd.snapshot.case.schema_version,'0.3.0');assert.deepEqual(affectedPfd.snapshot.positions['junction:j1'],{x:120,y:180});
 const secondPfd=await api(pageUrl+'synthetic-pfd');assert.deepEqual(secondPfd.snapshot.positions['unit:column-01'],{x:600,y:400});assert.equal(secondPfd.snapshot.positions['junction:j1'],undefined);assert.equal(secondPfd.snapshot.routes['stream:feed'],undefined);
 const pidPage=await api(pageUrl+'synthetic-pid');assert.equal(pidPage.kind,'pid');assert.equal(pidPage.snapshot.pid.items[0].status,'needs-review');assert.equal(pidPage.snapshot.pid.items[0].reviewer,null);
 assert.equal((await fetch(origin+pageUrl+'synthetic-other')).status,404);
 await evaluate(`${simulationPanel}.querySelector('button').click()`);
 const pagePanel=`${simulationPanel}.querySelector('.branch-staged')`;
 await waitFor(()=>evaluate(`${pagePanel}?.innerText.includes('受影响 PFD 图页（只读）') && !!${pagePanel}.querySelector('[data-cell-id="junction:j1"]')`));
 await waitFor(()=>evaluate(`!!${pagePanel}.querySelector('[data-cell-id="stream:feed"]') && !!${pagePanel}.querySelector('[data-cell-id="stream:branch-a"]')`));
 await sleep(1000);await evaluate(`${pagePanel}.querySelector('.pfd-review button').click()`);
 const pageReview=await waitFor(()=>evaluate(`[...${pagePanel}.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>/检查完成|未完成布局检查|请重新检查/.test(t))`));
 await evaluate(`${pagePanel}.scrollIntoView({block:'start'})`);await sleep(300);const pageShot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-branch-application-pfd.png',Buffer.from(pageShot.data,'base64'));
 console.log(JSON.stringify({pfdPageReview:pageReview}));
 await evaluate(`[...${simulationPanel}.querySelectorAll('li')].find(e=>e.innerText.includes('合成关联 PFD')).querySelector('button').click()`);
 await waitFor(()=>evaluate(`${pagePanel}?.innerText.includes('合成关联 PFD [synthetic-pfd]') && !!${pagePanel}.querySelector('[data-cell-id="junction:j1"]')`));
 await sleep(1000);await evaluate(`${pagePanel}.querySelector('.pfd-review button').click()`);
 const secondReview=await waitFor(()=>evaluate(`[...${pagePanel}.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>/检查完成|未完成布局检查|请重新检查/.test(t))`));
 await evaluate(`${pagePanel}.scrollIntoView({block:'start'})`);await sleep(300);const secondShot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-branch-application-pfd-second.png',Buffer.from(secondShot.data,'base64'));
 console.log(JSON.stringify({secondPfdPageReview:secondReview}));
 await evaluate(`[...${simulationPanel}.querySelectorAll('li')].find(e=>e.innerText.includes('合成关联 P&ID')).querySelector('button').click()`);
 await waitFor(()=>evaluate(`${pagePanel}?.innerText.includes('受影响 P&ID 候选示意（只读）') && !!${pagePanel}.querySelector('[data-cell-id="junction:j1"]')`));
 assert.ok(await evaluate(`${pagePanel}.innerText.includes('不绘制未明确的接管或控制线')`));
 assert.ok(await evaluate(`${pagePanel}.querySelector('[data-cell-id="pid:'+${JSON.stringify(proposed.pid.items[0].id)}+'"]')`));
 const pidNodeExpression=`${pagePanel}.querySelector('[data-cell-id="pid:'+${JSON.stringify(proposed.pid.items[0].id)}+'"]')`;
 const pidNodeBefore=await evaluate(`(()=>{const e=${pidNodeExpression},r=e.getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height/2,transform:e.getAttribute('transform')}})()`);
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:pidNodeBefore.x,y:pidNodeBefore.y});
 await page.send('Input.dispatchMouseEvent',{type:'mousePressed',x:pidNodeBefore.x,y:pidNodeBefore.y,button:'left',buttons:1,clickCount:1});
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:pidNodeBefore.x+40,y:pidNodeBefore.y+30,button:'left',buttons:1});
 await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:pidNodeBefore.x+40,y:pidNodeBefore.y+30,button:'left',buttons:0,clickCount:1});
 assert.equal(await evaluate(`${pidNodeExpression}.getAttribute('transform')`),pidNodeBefore.transform);
 await waitFor(()=>evaluate(`${pagePanel}?.innerText.includes('已尝试整理') || ${pagePanel}?.innerText.includes('自动标注未完成')`));
 const pidLabels=await evaluate(`${pagePanel}.innerText.split(String.fromCharCode(10)).find(t=>t.includes('已尝试整理')||t.includes('自动标注未完成'))`);
 await evaluate(`(()=>{const previous=window.fetch.bind(window);window.fetch=async(...args)=>{const response=await previous(...args);if(String(args[0]).includes('/api/pfd/layout-review')){window.__pidGeom=await response.clone().json();window.__pidSpec=JSON.parse(args[1].body)}return response}})()`);
 await sleep(1000);await evaluate(`${pagePanel}.querySelector('.pfd-review button').click()`);
 const pidReview=await waitFor(()=>evaluate(`[...${pagePanel}.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>/有限几何检查|未完成布局检查|请重新检查/.test(t)&&!t.includes('仅检查'))`));
 await evaluate(`${pagePanel}.scrollIntoView({block:'start'})`);await sleep(300);const pidShot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-branch-application-pid.png',Buffer.from(pidShot.data,'base64'));
 const pidSpec=await evaluate('window.__pidSpec');assert.ok(pidSpec.edges.some(e=>e.id==='stream:feed'));
 assert.ok(!pidSpec.edges.some(e=>e.from?.startsWith('pid:')||e.to?.startsWith('pid:')));
 assert.ok(pidSpec.labels.some(l=>l.owner==='pid:'+proposed.pid.items[0].id && l.text.includes('关联物流')));
 console.log(JSON.stringify({pidLabels,pidCandidateReview:pidReview,pidFindings:await evaluate('window.__pidGeom?.findings'),pidSpec}));
 await evaluate(`(()=>{const priorFetch=window.fetch.bind(window);window.fetch=async(...args)=>{const response=await priorFetch(...args);if(String(args[0]).endsWith('/application-preview/pages/'+${JSON.stringify(original.id)})&&!window.__heldSheetSwitch){window.__heldSheetSwitch=true;await new Promise(r=>window.__releaseSheetSwitch=r)}return response}})()`);
 await evaluate(`${simulationPanel}.querySelector('button').click()`);await waitFor(()=>evaluate('window.__heldSheetSwitch===true'));
 await evaluate(`[...${simulationPanel}.querySelectorAll('li')].find(e=>e.innerText.includes('合成关联 PFD')).querySelector('button').click()`);
 await waitFor(()=>evaluate(`${pagePanel}?.innerText.includes('合成关联 PFD [synthetic-pfd]') && !!${pagePanel}.querySelector('[data-cell-id="junction:j1"]')`));
 await evaluate('window.__releaseSheetSwitch()');await sleep(400);assert.ok(await evaluate(`${pagePanel}.innerText.includes('合成关联 PFD [synthetic-pfd]')`));
 
 await evaluate(`(()=>{const priorFetch=window.fetch.bind(window);window.fetch=async(...args)=>{const response=await priorFetch(...args);if(String(args[0]).includes('/application-preview/pages/')&&!window.__heldSheet){window.__heldSheet=true;await new Promise(r=>window.__releaseSheet=r)}return response}})()`);
 await evaluate(`${simulationPanel}.querySelector('button').click()`);await waitFor(()=>evaluate('window.__heldSheet===true'));
 await click('模拟跨页应用');await waitFor(()=>evaluate(`${simulationPanel}?.innerText.includes('内存模拟已构造')`));
 await evaluate('window.__releaseSheet()');await sleep(400);assert.equal(await evaluate(`!!${pagePanel}`),false);
 
 await evaluate("[...document.querySelectorAll('.branch-preview-panel > .branch-staged')].find(e=>e.querySelector('h4')?.textContent==='草稿图页影响（只读）').scrollIntoView({block:'center'})");await sleep(300);
 const image=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-branch-shared-impact.png',Buffer.from(image.data,'base64'));
 const after=await api(`/api/assets/drawing/${shared.id}`);assert.equal(after.version,1);assert.deepEqual(after.snapshot,snap);
 await click('检查已保存图册的升级影响');
 const bookReport=await api(`/api/drawings/${shared.id}/versions/1/branch-book-upgrade-preview`);
 assert.equal(bookReport.binding_scope,'shared');assert.deepEqual(bookReport.pages.map(p=>p.sheet_id),[original.id,'synthetic-pid','synthetic-other','synthetic-pfd']);
 assert.deepEqual(bookReport.pages.map(p=>p.model_id),['a','a','b','a']);assert.equal(bookReport.pages[1].pid_candidate_count,proposed.pid.items.length);assert.equal(bookReport.pages[1].pid_decision_count,1);
 assert.ok(bookReport.pages.every(p=>p.report.inferred_connections===0));
 const bookPanel="[...document.querySelectorAll('.branch-preview-panel > .branch-staged')].find(e=>e.querySelector('h4')?.textContent==='已保存图册的支路升级影响')";
 await waitFor(()=>evaluate(`${bookPanel}?.innerText.includes('已保存 V1') && ${bookPanel}?.innerText.includes('synthetic-pid')`));
 const bookText=await evaluate(`${bookPanel}.innerText`);assert.ok(bookText.includes('共享模型 a')&&bookText.includes('共享模型 b')&&bookText.includes('已决定 1'));
 await evaluate(`${bookPanel}.scrollIntoView({block:'start'})`);await sleep(300);const bookShot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-branch-book-upgrade.png',Buffer.from(bookShot.data,'base64'));
 await evaluate(`(()=>{const originalFetch=window.fetch.bind(window);window.fetch=async(...args)=>{const response=await originalFetch(...args);if(String(args[0]).includes('/branch-book-upgrade-preview')&&!window.__heldBook){window.__heldBook=true;await new Promise(r=>window.__releaseBook=r)}return response}})()`);
 await click('检查已保存图册的升级影响');await waitFor(()=>evaluate('window.__heldBook===true'));
 await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${shared.id}`)).version===2);
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='检查已保存图册的升级影响'&&!b.disabled)"));
 await click('检查已保存图册的升级影响');await waitFor(()=>evaluate(`${bookPanel}?.innerText.includes('已保存 V2')`));
 await evaluate('window.__releaseBook()');await sleep(400);assert.ok(await evaluate(`${bookPanel}?.innerText.includes('已保存 V2')`));
 assert.equal((await api(`/api/drawings/${shared.id}/branch-drafts/${draft.id}/application-preview`)).stale,true);
 assert.equal((await api(pageUrl+original.id)).stale,true);
 assert.deepEqual((await api(`/api/assets/drawing/${shared.id}/versions/1`)).snapshot,snap);
 console.log(JSON.stringify({status:'PASS',shared:shared.id,affected:report.affected_pages.map(x=>x.sheet_id),excluded:'synthetic-other',junctions:['j1'],decisions:1,manualRoutes:['feed'],bookPages:bookReport.pages.length,simulation:'read-only',staleBookResponse:'ignored',version:2,screenshots:['/tmp/aspen-branch-shared-impact.png','/tmp/aspen-branch-book-upgrade.png','/tmp/aspen-branch-application-preview.png']}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
