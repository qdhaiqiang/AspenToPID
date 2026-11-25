// Verify design-condition and port-offset numeric input in an isolated browser.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm,readdir} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190/').replace(/\/$/,'');
if(process.env.ASPEN_TEST_ALLOW_WRITES!=='1'||!process.env.ASPEN_TEST_URL||new URL(origin).port==='3188'||!['127.0.0.1','localhost'].includes(new URL(origin).hostname))throw Error('须明确指定隔离服务');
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
 const name=`合成设计规则 ${Date.now()}`;
 await click('图纸版本');await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');const row=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>!prior.has(x.id)&&x.name===name));
 const v1=await api(`/api/assets/drawing/${row.id}/versions/1`);const basis1=await api(`/api/drawings/${row.id}/versions/1/basis`);
 await click('绘图依据');await openSummary('项目绘图规则');
 const label='所有设备须填写设计温度、设计绝压及依据';await waitFor(()=>evaluate(`[...document.querySelectorAll('.rule-choice')].some(e=>e.textContent.trim()===${JSON.stringify(label)})`));
 const checkbox=`[...document.querySelectorAll('.rule-choice')].find(e=>e.textContent.trim()===${JSON.stringify(label)}).querySelector('input')`;
 assert.equal(await evaluate(`${checkbox}.disabled`),false);await evaluate(`${checkbox}.click()`);await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='应用绘图规则'&&!b.disabled)"));await click('应用绘图规则');await waitFor(()=>evaluate("document.body.innerText.includes('规则已应用到当前图页草稿')"));
 await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${row.id}`)).version===2);
 const v2=await api(`/api/assets/drawing/${row.id}/versions/2`),basis2=await api(`/api/drawings/${row.id}/versions/2/basis`),issues2=basis2.evidence.issues;
 assert.equal(v2.snapshot.case.drawing_rules.require_equipment_design_conditions,true);assert.equal(issues2.filter(i=>i.code==='DESIGN_TEMPERATURE_PENDING').length,v2.snapshot.case.units.length);assert.equal(issues2.filter(i=>i.code==='DESIGN_PRESSURE_PENDING').length,v2.snapshot.case.units.length);
 assert.ok(!basis1.evidence.issues.some(i=>i.code?.startsWith('DESIGN_')));assert.deepEqual((await api(`/api/drawings/${row.id}/versions/1/basis`)).evidence,basis1.evidence);
 await click('流程图');await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"unit:column-01\"]')"));
 const point=await evaluate("(()=>{const r=document.querySelector('[data-cell-id=\"unit:column-01\"]').getBoundingClientRect();return{x:r.x+r.width/2,y:r.y+r.height/2}})()");await page.send('Input.dispatchMouseEvent',{type:'mousePressed',...point,button:'left',buttons:1,clickCount:1});await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',...point,button:'left',buttons:0,clickCount:1});
 await waitFor(()=>evaluate("!![...document.querySelectorAll('label.property-field')].find(l=>l.textContent.trim()==='设计温度 (K)')?.querySelector('input')"));
 async function setField(label,value){await evaluate(`(()=>{const e=[...document.querySelectorAll('label.property-field')].find(l=>l.textContent.trim()===${JSON.stringify(label)}).querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(value)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);await sleep(100)}
 await setField('设计温度 (K)','450');await setField('设计温度 (K)依据','合成温度依据');await setField('设计压力 (Pa，绝压)','300000');await setField('设计压力 (Pa，绝压)依据','合成压力依据');await click('应用设备设计条件');await waitFor(()=>evaluate("document.body.innerText.includes('设计条件已应用到草稿')"));
 await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${row.id}`)).version===3);
 const v3=await api(`/api/assets/drawing/${row.id}/versions/3`),basis3=await api(`/api/drawings/${row.id}/versions/3/basis`),table=await api(`/api/drawings/${row.id}/versions/3/tables`),tower=table.equipment.rows.find(x=>x.id==='column-01');
 assert.equal(tower.design_temperature_k,450);assert.equal(tower.design_temperature_source,'合成温度依据');assert.equal(tower.design_pressure_pa_abs,300000);assert.equal(tower.design_pressure_source,'合成压力依据');
 assert.ok(!basis3.evidence.issues.some(i=>i.entity?.startsWith('column-01/')&&['DESIGN_TEMPERATURE_PENDING','DESIGN_PRESSURE_PENDING'].includes(i.code)));assert.deepEqual((await api(`/api/drawings/${row.id}/versions/2/basis`)).evidence,basis2.evidence);
 await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));await click('绘图依据');await openSummary('项目绘图规则');assert.equal(await evaluate(`${checkbox}.checked`),true);
 await writeFile('/tmp/aspen-equipment-design-rule.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
 const oldHook=`(()=>{const f=window.fetch.bind(window);window.fetch=async(...a)=>{const r=await f(...a);if(String(a[0]).includes('/api/health')){const x=await r.clone().json();delete x.features.equipment_design_rule;window.__oldHealthUsed=true;return new Response(JSON.stringify(x),{status:r.status,headers:r.headers})}return r}})()`;await page.send('Page.enable');await page.send('Page.addScriptToEvaluateOnNewDocument',{source:oldHook});await page.send('Page.reload');await waitFor(()=>evaluate("!!window.__oldHealthUsed && !!document.querySelector('[data-cell-id=\"unit:column-01\"]')"));await click('绘图依据');await openSummary('项目绘图规则');await waitFor(()=>evaluate(`${checkbox}?.disabled===true`));assert.ok(await evaluate("document.body.innerText.includes('当前服务尚不支持设备设计条件规则')"));
 console.log(JSON.stringify({status:'PASS',drawing:row.id,versions:[1,2,3],missingPerField:v2.snapshot.case.units.length,filledDevice:'column-01',basisAndTableAgree:true,oldBasisPreserved:true,reopened:true,oldServerDisabled:true,screenshot:'/tmp/aspen-equipment-design-rule.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
