// Integration probe: Chrome must actually exit and restart using the same disposable profile.
import {spawn} from 'node:child_process';
import {mkdtemp, readFile, rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';

const chrome = process.env.CHROME_BIN || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const url = process.env.ASPEN_TEST_URL || 'http://127.0.0.1:3190/';
const profile = await mkdtemp(join(tmpdir(), 'aspen-restart-check-'));
const duringDebounce = process.env.ASPEN_CRASH_DURING_DEBOUNCE === '1';
const duringTransaction = process.env.ASPEN_CRASH_IN_TRANSACTION === '1';
const crash = process.env.ASPEN_CRASH_TEST === '1' || duringDebounce || duringTransaction;
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
async function waitFor(fn, timeout = 15000) {
  const until = Date.now() + timeout;
  let error;
  while (Date.now() < until) {
    try { const value = await fn(); if (value) return value; } catch (e) { error = e; }
    await sleep(100);
  }
  throw error || new Error('Timed out waiting for browser state');
}
function cdp(wsUrl) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(wsUrl), pending = new Map(); let next = 0;
    ws.onerror = reject;
    ws.onopen = () => resolve({ws, send(method, params = {}) {
      return new Promise((done, fail) => {
        const id = ++next; pending.set(id, {done, fail}); ws.send(JSON.stringify({id, method, params}));
      });
    }});
    ws.onmessage = ({data}) => { const msg = JSON.parse(data); if (!msg.id) return; const p = pending.get(msg.id); pending.delete(msg.id); if (msg.error) p.fail(new Error(msg.error.message)); else p.done(msg.result); };
  });
}
async function start() {
  const child = spawn(chrome, ['--headless=new', '--no-first-run', '--no-default-browser-check', '--disable-gpu', '--remote-debugging-port=0', `--user-data-dir=${profile}`], {stdio:'ignore'});
  const port = await waitFor(async () => (await readFile(join(profile, 'DevToolsActivePort'), 'utf8')).trim().split('\n')[0]);
  const version = await waitFor(async () => (await fetch(`http://127.0.0.1:${port}/json/version`)).json());
  const browser = await cdp(version.webSocketDebuggerUrl);
  const target = await (await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(url)}`, {method:'PUT'})).json();
  const page = await cdp(target.webSocketDebuggerUrl);
  async function evaluate(expression) {
    const result = await page.send('Runtime.evaluate', {expression, awaitPromise:true, returnByValue:true});
    if (result.exceptionDetails) throw new Error(result.exceptionDetails.exception?.description || result.exceptionDetails.text);
    return result.result.value;
  }
  await waitFor(() => evaluate("document.querySelector('.titlebar-document')?.textContent"));
  return {child, browser, page, evaluate};
}
async function stop(instance) {
  const exited = new Promise(resolve => instance.child.once('exit', resolve));
  instance.browser.send('Browser.close').catch(() => {});
  await Promise.race([exited, sleep(5000).then(() => { throw new Error('Chrome failed to exit'); })]);
}
let running;
try {
  running = await start();
  await running.evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='图册与图签').click()");
  await waitFor(() => running.evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='项目名称')?.querySelector('input')"));
  await running.evaluate(`(() => {const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='项目名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,'浏览器进程重启恢复测试');e.dispatchEvent(new Event('input',{bubbles:true}));})()`);
  await waitFor(() => running.evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent==='本地恢复草稿已保存。')"));
  if (duringTransaction) await running.evaluate(`(() => {const put=IDBObjectStore.prototype.put;IDBObjectStore.prototype.put=function(value,...args){const req=put.call(this,value,...args);if(value?.payload?.snapshot?.drawing_book?.project?.project_name==='正在事务内写入的修改'){const store=this;window.__heldDraftTransaction=true;const keep=()=>{const r=store.get(value.id);r.onsuccess=keep};keep()}return req}})()`);
  if (duringDebounce || duringTransaction) await running.evaluate(`(() => {const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='项目名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(duringTransaction ? '正在事务内写入的修改' : '尚未写入的最后修改')});e.dispatchEvent(new Event('input',{bubbles:true}));})()`);
  if (duringTransaction) await waitFor(() => running.evaluate('window.__heldDraftTransaction === true'));
  if (crash) {
    const exited = new Promise(resolve => running.child.once('exit', resolve));
    running.child.kill('SIGKILL');
    await Promise.race([exited, sleep(5000).then(() => { throw new Error('Chrome failed to terminate'); })]);
  } else await stop(running);
  running = null;
  await rm(join(profile, 'DevToolsActivePort'), {force:true});
  running = await start();
  await running.evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='图纸版本').click()");
  await waitFor(() => running.evaluate("[...document.querySelectorAll('button')].some(e=>e.textContent.trim()==='恢复本地草稿')"));
  await running.evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='恢复本地草稿').click()");
  await waitFor(() => running.evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='确认替换')"));
  await running.evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='确认替换').click()");
  await waitFor(() => running.evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent.includes('已恢复本地草稿'))"));
  await running.evaluate("[...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='图册与图签').click()");
  const project = await waitFor(() => running.evaluate("[...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='项目名称')?.querySelector('input')?.value"));
  assert.equal(project, '浏览器进程重启恢复测试');
  console.log(`PASS: Chrome ${crash ? 'was killed' : 'exited'}${duringDebounce ? ' during the debounce interval' : duringTransaction ? ' during an open IndexedDB transaction' : ''} and restarted; restored the last saved local draft from the same disposable profile.`);
} finally {
  if (running) await stop(running).catch(() => running.child.kill());
  await rm(profile, {recursive:true, force:true});
}
