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
  const id='696c857b-9bb8-43cb-bf0b-9be8493822b5';
  const original=await api(`/api/assets/drawing/${id}/versions/1`);
  assert.equal(original.head_version,1);assert.equal(original.snapshot.pid,null);
  assert.ok(original.snapshot.annotations.some(a=>a.id==='candidate-feed-valve'));
  const name=original.name;
  await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await evaluate('window.confirm=()=>true');
  await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
  await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);
  await sleep(300);await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));
  await click('流程图');await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\\\"annotation:candidate-feed-valve\\\"]')"));
  await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='转换旧图标为管线对象')"));
  await click('转换旧图标为管线对象');
  await waitFor(()=>evaluate("document.querySelectorAll('[data-cell-id^=\\\"pfd-control:\\\"]').length===6"));
  await click('整页显示');await sleep(1000);
  await writeFile('/tmp/aspen-migrated-controls.png',Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
  await click('展开布局检查');await waitFor(()=>evaluate("document.querySelector('.pfd-review .review-toggle')?.getAttribute('aria-expanded')==='true'"));
  await evaluate("(()=>{const f=window.fetch.bind(window);window.fetch=async(...a)=>{const r=await f(...a);if(String(a[0]).includes('/api/pfd/layout-review')){window.__review=await r.clone().json();window.__spec=JSON.parse(a[1].body)}return r}})()");
  await evaluate("document.querySelector('.pfd-review > button').click()");
  const review=await waitFor(()=>evaluate('window.__review'));const spec=await evaluate('window.__spec');
  await writeFile('/tmp/aspen-migrated-controls-review.json',JSON.stringify({review,spec},null,2));
  console.log('migration layout',JSON.stringify({status:review.status,counts:review.counts,codes:review.findings.map(f=>f.code)}));
  assert.equal(review.metrics.pfd_control_bindings_checked,6);
  assert.ok(!review.findings.some(f=>['CONTROL_OFF_PIPE','CONTROL_LEAD_MISSING','CONTROL_LEAD_OFF_PIPE','CONTROL_SIGNAL_INVALID'].includes(f.code)));
  await click('图纸版本');await click('保存图纸版本');
  await waitFor(async()=>(await api(`/api/assets/drawing/${id}`)).version===2);
  const migrated=await api(`/api/assets/drawing/${id}/versions/2`);
  assert.equal(migrated.snapshot.pid.items.length,6);assert.equal(migrated.snapshot.pid.signals.length,2);
  assert.equal(migrated.snapshot.pid.source_version,1);assert.equal(migrated.snapshot.annotations.length,5);
  assert.deepEqual(migrated.snapshot.input_source,original.snapshot.input_source);
  assert.deepEqual(migrated.snapshot.case.streams,original.snapshot.case.streams);
  assert.deepEqual(migrated.snapshot.case.units,original.snapshot.case.units);
  const oldEvidence=await api(`/api/drawings/${id}/versions/1/input-sources/sheet-1`);
  const newEvidence=await api(`/api/drawings/${id}/versions/2/input-sources/sheet-1`);
  assert.equal(oldEvidence.source_sha256,original.snapshot.input_source.sha256);
  assert.equal(newEvidence.source_sha256,oldEvidence.source_sha256);
  await writeFile('/tmp/aspen-migrated-source.json',JSON.stringify(original.snapshot));
  await writeFile('/tmp/aspen-migrated-version.json',JSON.stringify(migrated.snapshot));
  console.log(JSON.stringify({status:'PASS',version:2,sourceEvidence:newEvidence.source_sha256,originalPreserved:true,output:'/tmp/aspen-migrated-version.json'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
