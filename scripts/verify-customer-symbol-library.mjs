// UI check in a disposable browser profile; saves only to that profile's local storage.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
import customer from '../src/cljs/aspen_to_pid/frontend/customer-symbols-v2.js';

const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3188').replace(/\/$/,'');
if(!['127.0.0.1','localhost'].includes(new URL(origin).hostname))throw Error('必须使用本地测试服务');
const dir=await mkdtemp(join(tmpdir(),'aspen-customer-library-'));
const sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms));
async function waitFor(fn,timeout=45000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('Timed out waiting for browser state')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;const timer=setTimeout(()=>{pending.delete(n);fail(Error(`CDP ${method} timed out`))},15000);pending.set(n,{done:value=>{clearTimeout(timer);done(value)},fail:error=>{clearTimeout(timer);fail(error)}});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);if(!p)return;pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
let child,browser;
try{
  child=spawn(chrome,['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
  const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
  browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
  const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json(),page=await cdp(target.webSocketDebuggerUrl);
  await page.send('Emulation.setDeviceMetricsOverride',{width:1800,height:1150,deviceScaleFactor:1,mobile:false});
  async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
  await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='图例管理')"));
  await evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='图例管理').click()");
  await waitFor(()=>evaluate(`document.querySelectorAll('.customer-symbol-card').length===${customer.symbols.length}`));
  const state=await evaluate(`({heading:document.querySelector('.customer-symbol-library h3').textContent,groups:[...document.querySelectorAll('.customer-symbol-group h4')].map(e=>e.textContent),sections:[...document.querySelectorAll('.legend-panel h3')].map(e=>e.textContent)})`);
  assert.match(state.heading,/客户内置图例/);assert.equal(state.groups.length,2);
  assert.match(state.groups[0],/具名图块/);assert.match(state.groups[1],/设备及附件/);
  assert.ok(state.sections.some(s=>s.includes('当前设备图例')));
  await writeFile('/tmp/aspen-customer-library-visible.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
  const setSearch=value=>evaluate(`(()=>{const e=document.querySelector('.customer-symbol-search input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(value)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
  await setSearch('截止阀');await waitFor(()=>evaluate("document.querySelectorAll('.customer-symbol-card').length===1"));
  const before=await evaluate("localStorage.getItem('aspen-p0-symbols-v1')");
  await evaluate("document.querySelector('.customer-symbol-card button').click()");
  const expected=customer.symbols.find(s=>s.name==='截止阀');
  await waitFor(()=>evaluate("document.querySelector('#symbol-editor input')?.value==='截止阀'"));
  assert.equal(await evaluate("[...document.querySelectorAll('#symbol-editor select')].find(e=>[...e.options].some(o=>o.value==='customer-vector'))?.value"),'customer-vector');
  assert.equal(await evaluate("localStorage.getItem('aspen-p0-symbols-v1')"),before,'复制草稿不应自动改写图例库');
  await evaluate("[...document.querySelectorAll('#symbol-editor button')].find(e=>e.textContent.trim()==='保存图例').click()");
  const stored=await waitFor(()=>evaluate("JSON.parse(localStorage.getItem('aspen-p0-symbols-v1')||'null')?.symbols?.find(s=>s.name==='截止阀'&&s.shape==='customer-vector')"));
  assert.deepEqual(stored.vector_snapshot,expected.geometry);
  await setSearch('就地仪表');await waitFor(()=>evaluate("document.querySelectorAll('.customer-symbol-card').length===2"));
  await evaluate("[...document.querySelectorAll('.customer-symbol-card')].find(e=>e.querySelector('strong').textContent==='就地仪表').querySelector('button').click()");
  await waitFor(()=>evaluate("!![...document.querySelectorAll('#symbol-editor label')].find(e=>e.textContent.includes('图例文字：仪表功能'))"));
  await evaluate(`(()=>{const e=[...document.querySelectorAll('#symbol-editor label')].find(e=>e.textContent.includes('图例文字：仪表功能')).querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,'FT');e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
  await evaluate("[...document.querySelectorAll('#symbol-editor button')].find(e=>e.textContent.trim()==='保存图例').click()");
  const instrument=await waitFor(()=>evaluate("JSON.parse(localStorage.getItem('aspen-p0-symbols-v1')||'null')?.symbols?.find(s=>s.name==='就地仪表'&&s.shape==='customer-vector')"));
  assert.equal(instrument.vector_snapshot.elements.find(e=>e.field==='仪表功能').text,'FT');
  await page.send('Page.reload');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='图例管理')"));
  await evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='图例管理').click()");
  assert.ok(await evaluate("JSON.parse(localStorage.getItem('aspen-p0-symbols-v1')).symbols.some(s=>s.name==='就地仪表'&&s.vector_snapshot.elements.some(e=>e.field==='仪表功能'&&e.text==='FT'))"));
  if (process.env.ASPEN_WRITE_TEST_DB === '1') {
    assert.equal(new URL(origin).port,'3305','必须使用隔离测试数据库');
    await setSearch('固定管板式列管换热器');await waitFor(()=>evaluate("document.querySelectorAll('.customer-symbol-card').length===1"));
    await evaluate("document.querySelector('.customer-symbol-card button').click()");
    await evaluate("[...document.querySelectorAll('#symbol-editor button')].find(e=>e.textContent.trim()==='保存图例').click()");
    const saved=await waitFor(()=>evaluate("JSON.parse(localStorage.getItem('aspen-p0-symbols-v1')||'null')?.symbols?.find(s=>s.name==='固定管板式列管换热器'&&s.kind==='heat-exchanger')"));
    await waitFor(()=>evaluate(`!![...document.querySelectorAll('.mapping-row')].find(e=>e.querySelector('span')?.textContent==='换热器')?.querySelector('select')?.querySelector('option[value=\"${saved.id}\"]')`));
    await evaluate(`(()=>{const row=[...document.querySelectorAll('.mapping-row')].find(e=>e.querySelector('span')?.textContent==='换热器');const el=row.querySelector('select');Object.getOwnPropertyDescriptor(HTMLSelectElement.prototype,'value').set.call(el,${JSON.stringify(saved.id)});el.dispatchEvent(new Event('change',{bubbles:true}))})()`);
    await waitFor(()=>evaluate(`JSON.parse(localStorage.getItem('aspen-p0-symbols-v1')).mapping['heat-exchanger']===${JSON.stringify(saved.id)}`));
    await evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='流程图').click()");
    await waitFor(()=>evaluate(`[...document.querySelectorAll('.x6-node path')].some(e=>e.getAttribute('d')===${JSON.stringify(saved.vector_snapshot.elements[0].d)})`),60000);
    await writeFile('/tmp/aspen-customer-vector-canvas.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
    await evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='图纸版本').click()");
    await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='保存图例版本')"));
    await evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='保存图例版本').click()");
    const remote=await waitFor(async()=>{const res=await fetch(`${origin}/api/assets/library/default`);if(!res.ok)return null;const data=await res.json();return data.snapshot?.symbols?.find(s=>s.id===saved.id)?data:null},60000);
    assert.deepEqual(remote.snapshot.symbols.find(s=>s.id===saved.id).vector_snapshot,saved.vector_snapshot);
  }
  console.log(JSON.stringify({status:'PASS',converted:customer.symbols.length,unconverted:customer.omitted.length,mergedSearch:true,copySaveReload:true,editableAttribute:true,screenshot:'/tmp/aspen-customer-library-visible.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
