// Run against an isolated test server: ASPEN_TEST_URL=http://127.0.0.1:3301 node scripts/verify-continuous-candidate.mjs
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join,resolve} from 'node:path';
import assert from 'node:assert/strict';

const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3301').replace(/\/$/,'');
if(!process.env.ASPEN_TEST_URL || new URL(origin).port==='3188' || !['127.0.0.1','localhost'].includes(new URL(origin).hostname)) throw Error('必须明确指定隔离测试服务');
const dir=await mkdtemp(join(tmpdir(),'aspen-candidate-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=60000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('Timed out waiting for browser state')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;const timer=setTimeout(()=>{pending.delete(n);fail(Error(`CDP ${method} timed out`))},15000);pending.set(n,{done:value=>{clearTimeout(timer);done(value)},fail:error=>{clearTimeout(timer);fail(error)}});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);if(!p)return;pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
async function api(path){const r=await fetch(origin+path);if(!r.ok)throw Error(`HTTP ${r.status}: ${await r.text()}`);return r.json()}
let child,browser;
try{
  child=spawn(chrome,['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
  const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
  browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
  const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json(),page=await cdp(target.webSocketDebuggerUrl);
  await page.send('Emulation.setDeviceMetricsOverride',{width:1800,height:1150,deviceScaleFactor:1,mobile:false});
  async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
  const click=text=>evaluate(`[...document.querySelectorAll('button')].find(e=>e.textContent.trim()===${JSON.stringify(text)}&&!e.disabled)?.click()`);
  const drawn=()=>evaluate("document.querySelectorAll('[data-cell-id^=\"unit:\"]').length===7 && document.querySelectorAll('[data-cell-id^=\"stream:\"]').length===11 && document.querySelectorAll('[data-cell-id^=\"pfd-control:\"]').length===8");
  await waitFor(drawn);await evaluate('window.confirm=()=>true');
  assert.ok(await evaluate("document.body.innerText.includes('T101 连续精馏（可编辑候选，待确认）')"));
  assert.ok(await evaluate("document.querySelector('.drawing-tasks')?.textContent.includes('8 个阀门、仪表待核对')"));
  assert.ok(!await evaluate("document.querySelector('.drawing-workspace')?.textContent.includes('查看控制候选依据')"));
  await click('补充物流数据');
  await waitFor(()=>evaluate("document.querySelector('#basis-stream-csv')?.open && !document.querySelector('.basis-page')?.closest('.is-background')"));
  await evaluate("[...document.querySelectorAll('.basis-section > summary')].find(e=>e.textContent.includes('案例与组分来源')).parentElement.open=true");
  assert.ok(await evaluate("document.querySelector('.basis-page').textContent.includes('原始来源说明')"));
  await click('流程图');await click('核对阀门与仪表');
  await waitFor(()=>evaluate("document.querySelectorAll('.pid-list-item').length>=8"));
  await click('收起属性与 AI');
  await click('整页显示');await sleep(1200);
  await writeFile('/tmp/aspen-continuous-candidate.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
  const clip=await evaluate("(()=>{const r=document.querySelector('.pfd-sheet-stage > .drawing-sheet').getBoundingClientRect();return {x:r.x,y:r.y,width:r.width,height:r.height,scale:2}})()");
  await writeFile('/tmp/aspen-continuous-candidate-sheet.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png',clip})).data,'base64'));
  await click('展开布局检查');await waitFor(()=>evaluate("document.querySelector('.pfd-review .review-toggle')?.getAttribute('aria-expanded')==='true'"));
  await evaluate("(()=>{const f=window.fetch.bind(window);window.fetch=async(...a)=>{const r=await f(...a);if(String(a[0]).includes('/api/pfd/layout-review')){window.__review=await r.clone().json();window.__spec=JSON.parse(a[1].body)}return r}})()");
  await evaluate("document.querySelector('.pfd-review > button').click()");
  const review=await waitFor(()=>evaluate('window.__review'));
  const spec=await evaluate('window.__spec');
  await writeFile('/tmp/aspen-continuous-candidate-review.json',JSON.stringify({review,spec},null,2));
  // Both proposed valve graphics must actually sit on their intended pipes.
  for(const [mark,pipe] of [['feed-valve','FEED'],['reflux-valve','CAND-REFLUX'],['dist-valve','DIST'],['bottom-valve','BOTTOM']]){
    const [x,y,w,h]=spec.nodes.find(a=>a.id===`pfd-control:${mark}`).bbox;
    const center=[x+w/2,y+h/2];
    const path=spec.edges.find(e=>e.id===`stream:${pipe}`).points;
    const distance=(p,a,b)=>{const dx=b[0]-a[0],dy=b[1]-a[1],t=Math.max(0,Math.min(1,((p[0]-a[0])*dx+(p[1]-a[1])*dy)/(dx*dx+dy*dy||1)));return Math.hypot(p[0]-a[0]-t*dx,p[1]-a[1]-t*dy)};
    assert.ok(path.slice(1).some((b,i)=>distance(center,path[i],b)<2),`${mark} 没有贴到 ${pipe}`);
  }
  for(const [signalId,valveId] of [['feed-flow-control','feed-valve'],['reflux-flow-control','reflux-valve']]){
    const [x,y,w]=spec.nodes.find(n=>n.id===`pfd-control:${valveId}`).bbox;
    const end=spec.control_signals.find(e=>e.id===`pfd-signal:${signalId}`).points.at(-1);
    assert.ok(Math.hypot(end[0]-(x+w/2),end[1]-y)<2,`${signalId} 未连接到阀门的候选执行机构`);
  }
  console.log('layout:',JSON.stringify({counts:review.counts,codes:review.findings.map(f=>f.code)}));
  const candidatePointKeys=await evaluate(`(()=>{const d=window.cljs.core.deref(window.re_frame.db.app_db),kw=window.cljs.core.keyword,p=window.cljs.core.get(d,kw('positions')),v=window.cljs.core.get(p,'unit:CAND-FEED-PUMP');return {keyword:!!window.cljs.core.get(v,kw('x')),string:!!window.cljs.core.get(v,'x')}})()`);
  assert.equal(candidatePointKeys.keyword,true,'内置候选坐标键应为关键字');
  assert.equal(candidatePointKeys.string,false,'内置候选坐标键不应残留字符串');
  await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
  const name=`连续候选隔离验证 ${Date.now()}`;
  await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
  await click('保存图纸版本');const row=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
  await waitFor(()=>evaluate(`(()=>{const d=window.cljs.core.deref(window.re_frame.db.app_db);return window.cljs.core.get(window.cljs.core.get(d,window.cljs.core.keyword('remote')),window.cljs.core.keyword('drawing-base'))===1})()`));
  assert.equal(await evaluate("document.body.innerText.includes('已保存，画布又发生变化，请再次保存')"),false,'首次保存后快照必须与已保存版本一致');
  const saved=await api(`/api/assets/drawing/${row.id}/versions/1`);
  assert.equal(saved.snapshot.case.units.length,7);assert.equal(saved.snapshot.case.streams.length,11);
  assert.equal(saved.snapshot.pid.items.length,8);assert.equal(saved.snapshot.pid.signals.length,2);
  assert.ok(saved.snapshot.positions['unit:T101CONT']);
  await click('流程图');await waitFor(drawn);await click('适应画布');await sleep(500);
  const before=saved.snapshot.pid.items.find(a=>a.id==='feed-fic').pfd_anchor;
  const spot=await evaluate(`(()=>{const cell=document.querySelector('[data-cell-id="pfd-control:feed-fic"]'),r=cell.getBoundingClientRect(),x=r.x+r.width/2,y=r.y+r.height/2;return {x,y,id:document.elementFromPoint(x,y)?.closest('[data-cell-id]')?.getAttribute('data-cell-id')}})()`);
  assert.equal(spot.id,'pfd-control:feed-fic',JSON.stringify(spot));
  await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:spot.x,y:spot.y});
  await page.send('Input.dispatchMouseEvent',{type:'mousePressed',x:spot.x,y:spot.y,button:'left',buttons:1,clickCount:1});
  for(let i=1;i<=8;i++)await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:spot.x+20*i/8,y:spot.y+12*i/8,button:'left',buttons:1});
  await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:spot.x+20,y:spot.y+12,button:'left',buttons:0,clickCount:1});
  await sleep(500);await click('保存图纸版本');
  await waitFor(async()=>(await api(`/api/assets/drawing/${row.id}`)).version===2);
  const moved=await api(`/api/assets/drawing/${row.id}/versions/2`);
  assert.notDeepEqual(moved.snapshot.pid.items.find(a=>a.id==='feed-fic').pfd_anchor,before,'仪表对象未能拖动保存');
  assert.equal(await evaluate("document.querySelectorAll('[data-cell-id=\"pfd-control:feed-fic\"]').length"),1,'拖动后出现重复仪表图元');
  const movedPath=await evaluate("document.querySelector('[data-cell-id=\"pfd-control:feed-fic\"]').getAttribute('transform')");
  await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));
  await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
  await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);
  await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));
  await click('流程图');await waitFor(drawn);await sleep(1000);
  assert.equal(await evaluate("document.querySelector('[data-cell-id=\"pfd-control:feed-fic\"]').getAttribute('transform')"),movedPath,'重开后仪表位置未保留');
  const raw=process.env.ASPEN_T101_RUN;
  if(raw){
    await evaluate("[...document.querySelectorAll('label')].find(e=>e.textContent.includes('导入 T101CONT 运行')).querySelector('input').id='candidate-test-import'");
    const doc=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'#candidate-test-import'});
    await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[resolve(raw)]});
    await waitFor(async()=>await drawn() && await evaluate("document.querySelector('select[aria-label=\"选择内置案例\"]')?.value === ''"));
    await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
    const importedName=`真实运行候选隔离验证 ${Date.now()}`;
    await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(importedName)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
    await click('保存图纸版本');const imported=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===importedName));
    const v=await api(`/api/assets/drawing/${imported.id}/versions/1`);assert.equal(v.snapshot.case.units.length,7);
    assert.equal(v.snapshot.input_source.sha256,'d878a369235b60ee79b6cd39232b8a04b51e551a4a1604e580cc139e7988a8fd');
    assert.deepEqual(v.snapshot.case.components.map(c=>c.name),['乙二醇','己二醇','甘油']);
    console.log('raw input imported and archived:',v.snapshot.input_source.sha256);
  }
  console.log(JSON.stringify({status:'PASS',drawing:row.id,units:7,streams:11,savedAndReopened:true,candidateInstrumentDraggedAndSaved:true,screenshot:'/tmp/aspen-continuous-candidate.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
