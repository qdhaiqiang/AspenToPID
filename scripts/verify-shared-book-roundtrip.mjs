// Real Chrome download and file input with disposable profile and synthetic drawings.
// The file input is populated via CDP; the operating-system picker is not exercised.
import {spawn} from 'node:child_process';
import {mkdtemp, readFile, readdir, rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';

const chrome = process.env.CHROME_BIN || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin = (process.env.ASPEN_TEST_URL || 'http://127.0.0.1:3190/').replace(/\/$/, '');
const large = process.env.ASPEN_LARGE_BOOK_TEST === '1';
const work = await mkdtemp(join(tmpdir(), 'aspen-book-check-'));
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
async function waitFor(fn, timeout = 45000) {
  const until = Date.now() + timeout; let error;
  while (Date.now() < until) { try { const v = await fn(); if (v) return v; } catch (e) {error = e;} await sleep(100); }
  throw error || new Error('Timed out waiting for browser state');
}
function cdp(url) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url), pending = new Map(); let next = 0;
    ws.onerror = reject;
    ws.onopen = () => resolve({send(method, params = {}) { return new Promise((done, fail) => {const id = ++next; pending.set(id, {done, fail}); ws.send(JSON.stringify({id, method, params}));}); }});
    ws.onmessage = ({data}) => {const msg = JSON.parse(data); if (!msg.id) return; const p = pending.get(msg.id); pending.delete(msg.id); if (msg.error) p.fail(new Error(msg.error.message)); else p.done(msg.result);};
  });
}
async function api(path, options) {const response = await fetch(origin + path, options); const body = await response.json(); if (!response.ok) throw new Error(`${response.status}: ${JSON.stringify(body)}`); return body;}
const post = body => ({method:'POST', headers:{'content-type':'application/json'}, body:JSON.stringify(body)});
let child, browser;
try {
  const before = new Set((await api('/api/assets/drawing')).items.map(x => x.id));
  child = spawn(chrome, ['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(work,'profile')}`], {stdio:'ignore'});
  const port = await waitFor(async () => (await readFile(join(work,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
  browser = await cdp((await (await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
  await browser.send('Browser.setDownloadBehavior', {behavior:'allow', downloadPath:work});
  const target = await (await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`, {method:'PUT'})).json();
  const page = await cdp(target.webSocketDebuggerUrl);
  async function evaluate(expression) {
    const r = await page.send('Runtime.evaluate', {expression, awaitPromise:true, returnByValue:true});
    if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description || r.exceptionDetails.text);
    return r.result.value;
  }
  const click = text => evaluate(`[...document.querySelectorAll('button')].find(e=>e.textContent.trim()===${JSON.stringify(text)}&&!e.disabled)?.click()`);
  await waitFor(() => evaluate("!!document.querySelector('.titlebar-document')"));
  await evaluate('window.confirm=()=>true');
  await waitFor(() => evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent.trim()==='保存图纸版本'&&!e.disabled)"));
  await click('保存图纸版本');
  const base = await waitFor(async () => (await api('/api/assets/drawing')).items.find(x => !before.has(x.id)));
  const saved = await api(`/api/assets/drawing/${base.id}`);
  const snapshot = saved.snapshot;
  assert.equal(snapshot.drawing_book.sheets.length, 1);
  const original = snapshot.drawing_book.sheets[0];
  if (large) {
    const notes = 'synthetic test data '.repeat(2600);
    snapshot.case.provenance.notes = notes;
    original.snapshot.case.provenance.notes = notes;
  }
  const pageCount = large ? 20 : 2;
  for (let i = 1; i < pageCount; i++) {
    const duplicate = structuredClone(original);
    duplicate.id = `synthetic-page-${i + 1}`; duplicate.title = `合成图页 ${i + 1}`;
    snapshot.drawing_book.sheets.push(duplicate);
  }
  const assignments = Object.fromEntries(snapshot.drawing_book.sheets.map((s, i) => [s.id, large && i >= 10 ? 'synthetic-model-b' : 'synthetic-model-a']));
  const name = `合成共享文件交换 ${Date.now()}`;
  const seed = await api('/api/assets/drawing', post({name, snapshot, shared_assignments:assignments}));
  await click('图纸版本');
  await waitFor(() => evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='刷新图纸列表'&&!e.disabled)"));
  await click('刷新图纸列表');
  await waitFor(() => evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
  await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);
  await waitFor(() => evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)} || !![...document.querySelectorAll('button')].find(e=>e.textContent==='确认替换')`));
  await click('确认替换');
  await waitFor(() => evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));
  await click('图册与图签');
  await waitFor(() => evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='下载图册文件')"));
  await click('下载图册文件');
  const filename = await waitFor(async () => (await readdir(work)).find(x => x === 'aspen-drawing-book.json'));
  const filepath = join(work, filename);
  const exported = JSON.parse(await readFile(filepath, 'utf8'));
  assert.equal(exported.format, 'aspen-drawing-book/v2');
  assert.deepEqual(exported.page_models, assignments);
  assert.equal(exported.book.sheets.length, pageCount);
  const fileSize = (await readFile(filepath)).length;
  if (large) assert.ok(fileSize > 1024 * 1024, `expected a >1 MiB file, got ${fileSize}`);
  const doc = await page.send('DOM.getDocument');
  const input = await page.send('DOM.querySelector', {nodeId:doc.root.nodeId, selector:'.book-workspace label.upload-button input[type=file]'});
  assert.ok(input.nodeId);
  await page.send('DOM.setFileInputFiles', {nodeId:input.nodeId, files:[filepath]});
  await waitFor(() => evaluate("document.body.innerText.includes('核对导入的共享分组')"));
  const displayed = await evaluate("document.body.innerText");
  for (const [id, model] of Object.entries(assignments)) assert.ok(displayed.includes(`${id} → ${model}`));
  await click('确认保留共享分组');
  await waitFor(() => evaluate("document.body.innerText.includes('当前选择：保留共享分组')"));
  const beforeImport = new Set((await api('/api/assets/drawing')).items.map(x => x.id));
  await click('保存图纸版本');
  const result = await waitFor(async () => (await api('/api/assets/drawing')).items.find(x => !beforeImport.has(x.id)));
  const reopened = await api(`/api/assets/drawing/${result.id}`);
  assert.deepEqual(reopened.shared_model.page_models, assignments);
  assert.deepEqual(reopened.snapshot.drawing_book.sheets, exported.book.sheets);
  const sourceAgain = await api(`/api/assets/drawing/${seed.id}`);
  assert.equal(sourceAgain.version, 1);
  console.log(`PASS: browser downloaded ${filename} (${fileSize} bytes), selected the filesystem file via CDP, reimported and saved ${pageCount} pages with the same explicit groups. Source ${seed.id}, imported ${result.id}; native picker not exercised.`);
} finally {
  if (browser && child) {const exited = new Promise(resolve => child.once('exit', resolve)); browser.send('Browser.close').catch(() => {}); await Promise.race([exited, sleep(5000)]); if (child.exitCode === null) child.kill();}
  await rm(work, {recursive:true, force:true});
}
