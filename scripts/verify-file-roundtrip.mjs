// Chrome DevTools selects a real file path and Chrome writes the downloaded file to a disposable directory.
// This does not exercise the operating system's native file picker dialog.
import {spawn} from 'node:child_process';
import {mkdtemp, readFile, readdir, rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {resolve, join} from 'node:path';
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';

const chrome = process.env.CHROME_BIN || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const url = process.env.ASPEN_TEST_URL || 'http://127.0.0.1:3190/';
const sourcePath = resolve('fixtures/synthetic/fine-methanol-water.json');
const work = await mkdtemp(join(tmpdir(), 'aspen-file-check-'));
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
async function waitFor(fn, timeout = 15000) {
  const until = Date.now() + timeout; let error;
  while (Date.now() < until) { try { const result = await fn(); if (result) return result; } catch(e) { error=e; } await sleep(100); }
  throw error || new Error('Timed out waiting for browser state');
}
function cdp(url) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url), pending = new Map(); let next=0;
    ws.onerror=reject;
    ws.onopen=()=>resolve({send(method,params={}) { return new Promise((done,fail)=>{const id=++next;pending.set(id,{done,fail});ws.send(JSON.stringify({id,method,params}));}); }});
    ws.onmessage=({data})=>{const msg=JSON.parse(data);if(!msg.id)return;const p=pending.get(msg.id);pending.delete(msg.id);if(msg.error)p.fail(new Error(msg.error.message));else p.done(msg.result);};
  });
}
let child, browser;
try {
  child=spawn(chrome,['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(work,'profile')}`],{stdio:'ignore'});
  const port=await waitFor(async()=>(await readFile(join(work,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
  const version=await (await fetch(`http://127.0.0.1:${port}/json/version`)).json();
  browser=await cdp(version.webSocketDebuggerUrl);
  await browser.send('Browser.setDownloadBehavior',{behavior:'allow',downloadPath:work});
  const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(url)}`,{method:'PUT'})).json();
  const page=await cdp(target.webSocketDebuggerUrl);
  async function evaluate(expression) {
    const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});
    if(r.exceptionDetails)throw new Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);
    return r.result.value;
  }
  await waitFor(()=>evaluate("!!document.querySelector('input[type=file]') && !!document.querySelector('.titlebar-document')"));
  await evaluate("window.confirm=()=>true");
  const doc=await page.send('DOM.getDocument');
  const input=await page.send('DOM.querySelector',{nodeId:doc.root.nodeId,selector:'input[type=file]'});
  await page.send('DOM.setFileInputFiles',{nodeId:input.nodeId,files:[sourcePath]});
  await waitFor(()=>evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent.includes('首次保存会同时归档源文件'))"));
  await waitFor(()=>evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent==='本地恢复草稿已保存。')"));
  const row=await waitFor(()=>evaluate("(async()=>new Promise((resolve,reject)=>{const q=indexedDB.open('aspen-to-pid-draft-recovery');q.onsuccess=()=>{const r=q.result.transaction('drafts').objectStore('drafts').getAll();r.onsuccess=()=>resolve(r.result.find(x=>x.payload.source)?.id);r.onerror=()=>reject(r.error)}}))()"));
  await evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='保存图纸版本'&&!e.disabled).click()");
  await waitFor(()=>evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent.includes('图纸版本及首次输入文件已保存'))"));
  await evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='绘图依据').click()");
  await evaluate("(()=>{const e=[...document.querySelectorAll('summary')].find(x=>x.textContent.includes('案例与组分来源'));if(!e.parentElement.open)e.click()})()");
  await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='检查已归档文件')"));
  await evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='检查已归档文件').click()");
  await waitFor(()=>evaluate("!![...document.querySelectorAll('a')].find(e=>e.textContent.trim()==='下载已归档源文件')"));
  await evaluate("[...document.querySelectorAll('a')].find(e=>e.textContent.trim()==='下载已归档源文件').click()");
  const downloaded=await waitFor(async()=>{const names=await readdir(work);return names.find(name=>name==='input-v1.json');});
  const [original,copy]=await Promise.all([readFile(sourcePath),readFile(join(work,downloaded))]);
  assert.deepEqual(copy,original);
  const hash=createHash('sha256').update(copy).digest('hex');
  console.log(`PASS: actual browser file input and filesystem download match (${copy.length} bytes, sha256 ${hash}); drawing ${row}. Native picker dialog was not exercised.`);
} finally {
  if(browser&&child) {
    const exited=new Promise(resolve=>child.once('exit',resolve));browser.send('Browser.close').catch(()=>{});
    await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill();
  }
  await rm(work,{recursive:true,force:true});
}
