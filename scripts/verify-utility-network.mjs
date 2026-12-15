// Isolated browser test for proposed utilities; never use a production database.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join,resolve} from 'node:path';
import assert from 'node:assert/strict';
const origin=process.env.ASPEN_TEST_URL?.replace(/\/$/,'');
if(!origin || !['localhost','127.0.0.1'].includes(new URL(origin).hostname) || new URL(origin).port==='3188' || process.env.ASPEN_TEST_ALLOW_WRITES!=='1')throw Error('需要允许写入的本机隔离测试服务');
const dir=await mkdtemp(join(tmpdir(),'aspen-utility-ui-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=60000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('Timed out waiting for browser state')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;const timer=setTimeout(()=>{pending.delete(n);fail(Error(`CDP ${method} timed out`))},15000);pending.set(n,{done:v=>{clearTimeout(timer);done(v)},fail:e=>{clearTimeout(timer);fail(e)}});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);if(!p)return;pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
async function api(path){const r=await fetch(origin+path);if(!r.ok)throw Error(`HTTP ${r.status}: ${await r.text()}`);return r.json()}
let child,browser;
try{
 child=spawn('/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
 const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
 browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json(),page=await cdp(target.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:1600,height:1100,deviceScaleFactor:1,mobile:false});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 const click=text=>evaluate(`[...document.querySelectorAll('button')].find(e=>e.textContent.trim()===${JSON.stringify(text)}&&!e.disabled)?.click()`);
 await waitFor(()=>evaluate("!!document.querySelector('input[type=file]')"));await evaluate('window.confirm=()=>true');
 const doc=await page.send('DOM.getDocument'),input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'input[type=file]'});
 await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[resolve('fixtures/synthetic/methanol-water-30-99-simulation.json')]});
 await waitFor(()=>evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent.includes('首次保存会同时归档源文件'))"));
 async function openPlotBook(view, count) {
   await click(view);
   const region = view === '流程图' ? 'PFD 图纸浏览' : 'P&ID 图纸浏览';
   await waitFor(() => evaluate(`document.querySelector('.plot-toolbar')?.getAttribute('aria-label') === ${JSON.stringify(region)}`));
   await click('A1 分幅图册');
   await waitFor(() => evaluate(`document.querySelector('.plot-picker')?.options.length === ${count} && !!document.querySelector('.plot-paper img')?.naturalWidth`));
 }
 const onPaper = code => waitFor(() => evaluate(`document.querySelector('.plot-paper img')?.alt.startsWith(${JSON.stringify(code)}) && document.querySelector('.plot-paper img').naturalWidth > 0`));
 async function selectPaper(code) {
   await evaluate(`(() => {
     const picker = document.querySelector('.plot-picker');
     picker.value = ${JSON.stringify(code)};
     picker.dispatchEvent(new Event('change', {bubbles: true}));
   })()`);
   await onPaper(code);
 }
 const detail = '.plot-detail-editor';
 async function openPump(code, id) {
   await selectPaper(code);
   await click('编辑本页泵组');
   await waitFor(() => evaluate(`document.querySelector('${detail} [data-pump-station]')?.dataset.pumpStation === ${JSON.stringify(id)}`));
   assert.equal(await evaluate(`document.querySelectorAll('${detail} [data-pump-station]').length`), 1);
 }
 const tagInput = `document.querySelector('${detail} input[data-part="A-check"]')`;
 const editedTag = 'NRV-QA-613';
 async function enterCheckTag(tag) {
   await evaluate(`(() => { const input = ${tagInput}; input.focus(); input.value = ${JSON.stringify(tag)}; input.blur(); })()`);
 }
 await openPlotBook('流程图', 5);
 await selectPaper('PFD-003');
 await click('编辑总图');
 await openPlotBook('P&ID 初稿', 12);
 await openPump('PID-005', 'feed-pump-01');
 await enterCheckTag('NRV-633'); // Already used on the reflux pump.
 await waitFor(() => evaluate(`document.querySelector('${detail} [role=alert]')?.textContent.includes('唯一位号') && ${tagInput}.value === 'NRV-613'`));
 await enterCheckTag(editedTag);
 await waitFor(() => evaluate(`${tagInput}.value === ${JSON.stringify(editedTag)} && !document.querySelector('${detail} [role=alert]')`));
 await click('返回 PID-005 图页');
 await onPaper('PID-005');
 await openPump('PID-006', 'reflux-pump-01');
 assert.equal(await evaluate(`${tagInput}.value`), 'NRV-633');
 await click('返回 PID-006 图页');
 await onPaper('PID-006');
 await openPump('PID-007', 'bottom-pump-01');
 assert.equal(await evaluate(`${tagInput}.value`), 'NRV-653');
 await click('返回 PID-007 图页');
 await onPaper('PID-007');
 await selectPaper('PID-008');
 await click('编辑本页联锁');
 const matrixAction = `document.querySelector('${detail} [data-interlock="column-pressure-hh"] [data-effect-id="reflux-pump-01"]')`;
 await waitFor(() => evaluate(`!!${matrixAction}`));
 assert.equal(await evaluate(`${matrixAction}.checked`), false);
 await evaluate(`${matrixAction}.click()`);
 await waitFor(() => evaluate(`${matrixAction}.checked`));
 await click('返回 PID-008 图页');
 await onPaper('PID-008');
 await click('编辑总图');
 await click('流程图');
 await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 const name=`隔离公用工程测试 ${Date.now()}`;
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const drawing=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 const first=await api(`/api/assets/drawing/${drawing.id}/versions/1`);assert.equal(first.snapshot.pid.utilities.length,12);
 assert.equal(first.snapshot.pid.pump_stations.find(p => p.unit_id === 'feed-pump-01').tags['A-check'], editedTag);
 assert.ok(first.snapshot.pid.interlocks.find(r => r.id === 'column-pressure-hh').effects.some(e => e.kind === 'pump' && e.id === 'reflux-pump-01' && e.action === 'stop'));
 await evaluate("document.querySelector('summary[aria-label=\"新建图页\"]').click()");await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='新建 P&ID 图页'&&!b.disabled)"));await click('新建 P&ID 图页');
 await waitFor(()=>evaluate("document.querySelectorAll('[data-cell-id^=\"pid-util-pipe:\"]').length===10"));
 await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"pid:cws-control\"]') && !!document.querySelector('[data-cell-id=\"signal:overhead-pressure-control\"]')"));
 await waitFor(()=>evaluate("document.querySelectorAll('[data-cell-id=\"pid:condensate-trap\"] > path').length >= 10"));
 await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"pid-relief:candidate-column-relief\"]') && !!document.querySelector('[data-cell-id=\"pid-relief-in:candidate-column-relief\"]') && !!document.querySelector('[data-cell-id=\"pid-relief-out:candidate-column-relief\"]')"));
 const state=await evaluate(`({buttons:[...document.querySelectorAll('button')].map(b=>b.textContent.trim()).filter(t=>t.includes('保存')),pipes:[...document.querySelectorAll('[data-cell-id^="pid-util-pipe:"]')].map(e=>e.getAttribute('data-cell-id'))})`);console.log(JSON.stringify(state));
 await writeFile('/tmp/aspen-utility-ui.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
 const save=()=>evaluate("[...document.querySelectorAll('.pid-panel button')].find(b=>b.textContent.trim()==='保存图纸版本'&&!b.disabled)?.click()");
 await save();await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===2);await sleep(1500);
 await openPlotBook('P&ID 初稿', 12);
 await selectPaper('PID-008');
 await click('编辑总图');
 const point=selector=>evaluate(`(()=>{const r=document.querySelector(${JSON.stringify(selector)}).getBoundingClientRect();return {x:r.x+r.width/2,y:r.y+r.height/2}})()`);
 const path=()=>evaluate("document.querySelector('[data-cell-id=\"pid-util-pipe:candidate-cws\"] path[pointer-events=\"none\"]').getAttribute('d')");
 const before=await path(),p=await point('[data-cell-id="pid-util:candidate-cws"]');
 const valveTransform=()=>evaluate("document.querySelector('[data-cell-id=\"pid:cws-control\"]').getAttribute('transform')");
 const valveBefore=await valveTransform();
 const nodePosition=()=>evaluate("document.querySelector('[data-cell-id=\"pid-util:candidate-cws\"]').getAttribute('transform')");
 const nodeBefore=await nodePosition();
 console.log('drag target',await evaluate(`document.elementFromPoint(${p.x},${p.y})?.outerHTML.slice(0,500)`));
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',...p});
 await page.send('Input.dispatchMouseEvent',{type:'mousePressed',...p,button:'left',buttons:1,clickCount:1});
 for(let i=1;i<=6;i++)await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:p.x+30*i/6,y:p.y-15*i/6,button:'left',buttons:1});
 console.log('during drag',await nodePosition());
 await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:p.x+30,y:p.y-15,button:'left',buttons:0,clickCount:1});
 await sleep(700);
 console.log('after drag',JSON.stringify({before,after:await path(),nodeBefore,nodeAfter:await nodePosition(),point:p,status:await evaluate("[...document.querySelectorAll('[role=status]')].map(e=>e.textContent).filter(Boolean).slice(-5)")}));
 assert.notEqual(await path(),before,'拖动公用工程边界后管线未更新');
 assert.notEqual(await valveTransform(),valveBefore,'移动公用工程管线后控制阀未跟随');await save();
 await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===3);
 const saved=await api(`/api/assets/drawing/${drawing.id}/versions/3`);
 assert.ok(saved.snapshot.pid.utilities.find(u=>u.id==='candidate-cws').position,'拖动位置未保存');
 await sleep(1500);
 const beforeEquipmentMove=await path(),eq=await evaluate(`(()=>{const node=document.querySelector('[data-cell-id="unit:condenser-01"]');
 const r=node.getBoundingClientRect();let hits=[];for(const fy of [.1,.2,.3,.4,.5,.6,.7,.8,.9])for(const fx of [.1,.2,.3,.4,.5,.6,.7,.8,.9]){
 const x=r.left+r.width*fx,y=r.top+r.height*fy,hit=document.elementFromPoint(x,y);
 if(hit?.closest('[data-cell-id]')?.getAttribute('data-cell-id')==='unit:condenser-01')return {x,y};hits.push(hit?.closest('[data-cell-id]')?.getAttribute('data-cell-id')||hit?.tagName);}throw Error('没有可拖动的设备图元 '+JSON.stringify({r:r.toJSON(),hits:[...new Set(hits)]}))})()`);
 console.log('equipment drag target',await evaluate(`document.elementFromPoint(${eq.x},${eq.y})?.outerHTML.slice(0,500)`));
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',...eq});
 await page.send('Input.dispatchMouseEvent',{type:'mousePressed',...eq,button:'left',buttons:1,clickCount:1});
 for(let i=1;i<=6;i++)await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:eq.x+24*i/6,y:eq.y+12*i/6,button:'left',buttons:1});
 await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:eq.x+24,y:eq.y+12,button:'left',buttons:0,clickCount:1});
 await sleep(900);assert.notEqual(await path(),beforeEquipmentMove,'设备移动时公用工程接管未跟随');
 await save();await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===4);await sleep(1500);
 const moved=await api(`/api/assets/drawing/${drawing.id}/versions/4`);assert.ok(moved.snapshot.positions['unit:condenser-01'],'设备位置未保存');
 await evaluate(`(()=>{const row=[...document.querySelectorAll('.pid-utilities li')].find(e=>e.textContent.includes('CWS')&&e.textContent.includes('condenser-01'));
 const select=row?.querySelector('select');if(!select)throw Error('公用工程接管方位编辑器不可用');
 Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype,'value').set.call(select,select.value==='right'?'left':'right');select.dispatchEvent(new Event('change',{bubbles:true}))})()`);
 await sleep(1200);await save();await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===5);await sleep(1500);
 const tapped=await api(`/api/assets/drawing/${drawing.id}/versions/5`);
 assert.notEqual(tapped.snapshot.pid.utilities.find(u=>u.id==='candidate-cws').tap.side,moved.snapshot.pid.utilities.find(u=>u.id==='candidate-cws').tap.side,'接管方位未保存');
 const reliefTransform=()=>evaluate("document.querySelector('[data-cell-id=\"pid-relief:candidate-column-relief\"]').getAttribute('transform')");
 const beforeColumn=await reliefTransform();
 const tower=await evaluate(`(()=>{const node=document.querySelector('[data-cell-id="unit:column-01"]');const r=node.getBoundingClientRect();
 for(const fy of [.1,.2,.3,.4,.5,.6,.7,.8,.9])for(const fx of [.1,.2,.3,.4,.5,.6,.7,.8,.9]){
 const x=r.left+r.width*fx,y=r.top+r.height*fy;if(document.elementFromPoint(x,y)?.closest('[data-cell-id]')?.getAttribute('data-cell-id')==='unit:column-01')return {x,y};}throw Error('没有可拖动的塔器图元')})()`);
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',...tower});
 await page.send('Input.dispatchMouseEvent',{type:'mousePressed',...tower,button:'left',buttons:1,clickCount:1});
 for(let i=1;i<=6;i++)await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:tower.x+20*i/6,y:tower.y+10*i/6,button:'left',buttons:1});
 await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:tower.x+20,y:tower.y+10,button:'left',buttons:0,clickCount:1});
 await sleep(700);assert.notEqual(await reliefTransform(),beforeColumn,'移动塔器后安全阀候选未跟随');
 const valveBeforeRelief=await reliefTransform(),rp=await point('[data-cell-id="pid-relief:candidate-column-relief"]');
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',...rp});
 await page.send('Input.dispatchMouseEvent',{type:'mousePressed',...rp,button:'left',buttons:1,clickCount:1});
 for(let i=1;i<=6;i++)await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:rp.x-15*i/6,y:rp.y-10*i/6,button:'left',buttons:1});
 await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:rp.x-15,y:rp.y-10,button:'left',buttons:0,clickCount:1});
 await sleep(700);assert.notEqual(await reliefTransform(),valveBeforeRelief,'安全阀候选无法独立移动');
 await evaluate(`(()=>{const row=[...document.querySelectorAll('.pid-utilities li')].find(e=>e.textContent.includes('保护泄放候选') && e.textContent.includes('column-01'));
 const input=row?.querySelector('input[maxlength="80"]');if(!input)throw Error('安全阀位号编辑器不可用');
 Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(input,'PSV-TEST');input.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await sleep(700);
 await save();await waitFor(async()=>(await api(`/api/assets/drawing/${drawing.id}`)).version===6);
 await waitFor(()=>evaluate("!![...document.querySelectorAll('.pid-panel button')].find(b=>b.textContent.trim()==='保存图纸版本'&&!b.disabled)"));
 if(process.env.ASPEN_TEST_FAST_SWITCH!=='1')await sleep(1200);
 const reliefSaved=await api(`/api/assets/drawing/${drawing.id}/versions/6`);
 assert.notDeepEqual(reliefSaved.snapshot.pid.utilities.find(u=>u.id==='candidate-column-relief').valve_offset,
   tapped.snapshot.pid.utilities.find(u=>u.id==='candidate-column-relief').valve_offset,'安全阀位置未保存');
 assert.equal(reliefSaved.snapshot.pid.utilities.find(u=>u.id==='candidate-column-relief').tag,'PSV-TEST','安全阀位号未保存');
 await click('A1 分幅图册');
 await waitFor(() => evaluate("document.querySelector('.plot-paper img')?.alt.includes('联锁因果矩阵') && document.querySelector('.plot-paper img').naturalWidth > 0"));
 const matrixPage = await evaluate("document.querySelector('.plot-picker').value");
 await click('编辑本页联锁');
 await waitFor(() => evaluate(`${matrixAction}?.checked`));
 await click(`返回 ${matrixPage} 图页`);
 await onPaper(matrixPage);
 await click('编辑总图');
 console.log('unmeasured rects',await evaluate(`Array.from(document.querySelectorAll('.x6-edge-label rect')).flatMap(e=>{
   const b=e.getBBox(),s=getComputedStyle(e);return b.width>0&&b.height>0?[]:[{edge:e.closest('.x6-edge')?.getAttribute('data-cell-id'),
     width:b.width,height:b.height,fill:s.fill,stroke:s.stroke,visibility:s.visibility}]
 })`));
 await evaluate(`(()=>{const original=window.fetch.bind(window);window.fetch=async(...args)=>{const r=await original(...args);if(String(args[0]).includes('/api/dwg/export')){window.__dwgRequest=JSON.parse(args[1].body);window.__dwgResponse=await r.clone().json()}return r}})()`);
 await click('DXF 交换');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='导出 DWG'&&!b.disabled)"));
 await click('导出 DWG');
 await sleep(1500);console.log('export state',await evaluate("[...document.querySelectorAll('[role=status]')].map(e=>e.textContent).filter(Boolean).slice(-5)"));
 const result=await waitFor(()=>evaluate('window.__dwgResponse'),90000);
 if(result.error)throw Error(JSON.stringify(result.error));
 const request=await evaluate('window.__dwgRequest');assert.equal(Object.keys(request.rendered.edges).filter(id=>id.startsWith('pid-util-pipe:')).length,10);
 assert.ok(request.rendered.nodes['pid:cws-control'] && request.rendered.edges['signal:overhead-pressure-control']);
 assert.ok(request.rendered.nodes['pid:condensate-trap'] && request.rendered.anchor_routes['utility:candidate-condensate']);
 assert.ok(request.rendered.nodes['pid-relief:candidate-column-relief'] && request.rendered.edges['pid-relief-in:candidate-column-relief'] && request.rendered.edges['pid-relief-out:candidate-column-relief']);
 assert.ok(request.rendered.anchor_routes['utility:candidate-cws'],'CAD 缺少控制阀绑定的公用工程路线');
 for(const id of ['signal:overhead-pressure-control','signal:bottom-temperature-control']){
   const path=request.rendered.edges[id],start=path.match(/^M\s*([-\d.]+)[ ,]+([-\d.]+)\s*L\s*([-\d.]+)[ ,]+([-\d.]+)/);
   assert.ok(start,`控制信号缺少起始线段：${id}`);
   assert.ok(Math.abs(+start[1]- +start[3])<0.05 || Math.abs(+start[2]- +start[4])<0.05,`控制信号出现斜线：${id} ${path}`);
 }
 assert.equal(result.dwg_version,'AC1024');assert.ok(result.entities>0);
 const printedMatrix = result.geometry_fidelity.plot_sheets.find(s => s.edit_target?.kind === 'interlocks');
 assert.equal(printedMatrix.sheet, 'PLOT-' + matrixPage);
 await writeFile('/tmp/aspen-utility-ui.dwg',Buffer.from(result.base64,'base64'));
 console.log(JSON.stringify({status:'PASS',drawing:drawing.id,version:6,utilityPipes:4,reliefCandidates:2,boundaryDragSaved:true,equipmentDragSaved:true,reliefDragSaved:true,tapEditSaved:true,dwgVersion:result.dwg_version,entities:result.entities,artifact:'/tmp/aspen-utility-ui.dwg'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
