// Verify the bundled reference entry against an isolated, writable service.
import {spawn} from 'node:child_process';
import {mkdtemp, readFile, rm, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join, resolve} from 'node:path';
import assert from 'node:assert/strict';

const origin = (process.env.ASPEN_TEST_URL || '').replace(/\/$/, '');
const url = origin && new URL(origin);
if (process.env.ASPEN_TEST_ALLOW_WRITES !== '1' || !url || url.port === '3188' ||
    !['127.0.0.1', 'localhost'].includes(url.hostname)) {
  throw Error('需显式指定允许创建测试图纸的本机隔离服务');
}
const chrome = process.env.CHROME_BIN || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const dir = await mkdtemp(join(tmpdir(), 'aspen-reference-entry-'));
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
async function waitFor(fn, timeout = 30000) {
  const end = Date.now() + timeout;
  let error;
  while (Date.now() < end) {
    try { const result = await fn(); if (result) return result; } catch (e) { error = e; }
    await sleep(100);
  }
  throw error || Error('Timed out waiting for browser state');
}
function cdp(url) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url), pending = new Map();
    let id = 0;
    ws.onerror = reject;
    ws.onopen = () => resolve({send(method, params = {}) {
      return new Promise((done, fail) => {
        const n = ++id;
        const timer = setTimeout(() => { pending.delete(n); fail(Error(`CDP ${method} timed out`)); }, 15000);
        pending.set(n, {done: value => {clearTimeout(timer); done(value);}, fail: error => {clearTimeout(timer); fail(error);}});
        ws.send(JSON.stringify({id: n, method, params}));
      });
    }});
    ws.onmessage = ({data}) => {
      const message = JSON.parse(data), p = pending.get(message.id);
      if (!p) return;
      pending.delete(message.id);
      message.error ? p.fail(Error(message.error.message)) : p.done(message.result);
    };
  });
}
async function api(path) {
  const response = await fetch(origin + path);
  if (!response.ok) throw Error(`HTTP ${response.status}: ${await response.text()}`);
  return response.json();
}

let child, browser;
try {
  child = spawn(chrome, ['--headless=new', '--no-first-run', '--no-default-browser-check', '--disable-gpu',
    '--remote-debugging-port=0', `--user-data-dir=${join(dir, 'profile')}`], {stdio: 'ignore'});
  const port = await waitFor(async () => (await readFile(join(dir, 'profile', 'DevToolsActivePort'), 'utf8')).trim().split('\n')[0]);
  browser = await cdp((await (await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
  const target = await (await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`, {method: 'PUT'})).json();
  const page = await cdp(target.webSocketDebuggerUrl);
  await page.send('Emulation.setDeviceMetricsOverride', {width: 1500, height: 1050, deviceScaleFactor: 1, mobile: false});
  async function evaluate(expression) {
    const result = await page.send('Runtime.evaluate', {expression, awaitPromise: true, returnByValue: true});
    if (result.exceptionDetails) throw Error(result.exceptionDetails.exception?.description || result.exceptionDetails.text);
    return result.result.value;
  }
  const click = text => evaluate(`[...document.querySelectorAll('button')].find(e=>e.textContent.trim()===${JSON.stringify(text)}&&!e.disabled)?.click()`);
  const book = JSON.parse(await readFile('fixtures/project/t101-reference-book.json', 'utf8')).book;
  const expected = book.sheets[0].snapshot;
  await waitFor(() => evaluate("!!document.querySelector('[data-cell-id=\"unit:T101CONT\"]')"), 60000);
  assert.equal(await evaluate("document.querySelectorAll('[data-cell-id^=\"unit:\"]').length"), 1);

  // Leave an unrelated source pending, then exercise cancel and confirm.
  await evaluate('window.confirm=()=>true');
  const sourcePath = resolve('fixtures/synthetic/fine-methanol-water.json');
  const source = await readFile(sourcePath);
  const doc = await page.send('DOM.getDocument');
  const input = await page.send('DOM.querySelector', {nodeId: doc.root.nodeId, selector: 'input[type=file]'});
  await page.send('DOM.setFileInputFiles', {nodeId: input.nodeId, files: [sourcePath]});
  await waitFor(() => evaluate("[...document.querySelectorAll('[role=status]')].some(e=>e.textContent.includes('首次保存会同时归档源文件'))"));
  await waitFor(() => evaluate("!!document.querySelector('[data-cell-id=\"unit:column-01\"]')"), 60000);
  await evaluate('window.__confirmCount=0;window.confirm=()=>{window.__confirmCount++;return false}');
  await click('打开客户完整参考图');
  assert.equal(await evaluate('window.__confirmCount'), 1);
  assert.ok(await evaluate("!!document.querySelector('[data-cell-id=\"unit:column-01\"]')"));
  await evaluate('window.confirm=()=>true');
  await click('打开客户完整参考图');
  await waitFor(() => evaluate("document.querySelectorAll('[data-cell-id^=\"unit:\"]').length===9 && document.querySelectorAll('[data-cell-id^=\"stream:\"]').length===31"), 60000);
  assert.ok(await evaluate("document.body.innerText.includes('客户 T-101 间歇参考图')"));
  assert.ok(await evaluate("document.body.innerText.includes('查看已有控制、阀门与仪表依据')"));
  await evaluate("[...document.querySelectorAll('summary')].find(e=>e.textContent.includes('对照客户参考图')).click()");
  await waitFor(() => evaluate("document.querySelector('img[alt*=\"间歇精馏参考图\"]')?.naturalWidth > 0"));
  assert.ok(await evaluate("document.body.innerText.includes('转换副本可能缺少图元或存在差异')"));
  await evaluate("[...document.querySelectorAll('summary')].find(e=>e.textContent.includes('对照客户参考图')).click()");
  if (!process.env.ASPEN_EARLY_LAYER) await sleep(1200);
  const checkToolbar = async mode => {
    const state = await evaluate(`(()=>{const sheet=document.querySelector('.pfd-sheet-stage > .drawing-sheet');
      const bar=document.querySelector('.pfd-canvas-shell > .drawing-toolbar');
      const paper=sheet.getBoundingClientRect(), controls=bar.getBoundingClientRect();
      return {inside:[...sheet.querySelectorAll('.drawing-toolbar, .pid-zoom-controls, .pfd-review, .layer-controls')].map(e=>e.outerHTML.slice(0,200)),
        paperTop:paper.top, toolbarBottom:controls.bottom,
        reviewInToolbar:bar.contains(document.querySelector('.pfd-review')),
        layerInToolbar:bar.contains(document.querySelector('.layer-controls')),
        zoomInToolbar:bar.contains(document.querySelector('[aria-label="放大 PFD"]'))}})()`);
    assert.deepEqual(state.inside, [], `${mode}：图纸内部仍有工作台控件`);
    assert.ok(state.reviewInToolbar && state.layerInToolbar && state.zoomInToolbar, `${mode}：控件未放入工具栏`);
    assert.ok(state.toolbarBottom <= state.paperTop + 1, `${mode}：工具栏覆盖了图纸 ${JSON.stringify(state)}`);
  };
  await checkToolbar('普通视图');
  const transform = () => evaluate("document.querySelector('.sheet-body .x6-graph-svg-viewport')?.getAttribute('transform')");
  const beforeZoom = await transform();
  await evaluate("document.querySelector('[aria-label=\"放大 PFD\"]').click()");
  await waitFor(async () => (await transform()) !== beforeZoom);
  await click('适应画布');
  await click('展开布局检查');
  await waitFor(() => evaluate("document.querySelector('.pfd-review .review-toggle')?.getAttribute('aria-expanded')==='true'"));
  await checkToolbar('展开布局检查');
  await click('收起布局检查');
  await evaluate("document.querySelector('.layer-controls summary').click()");
  await checkToolbar('展开图层设置');
  const endpoints = () => evaluate(`Object.fromEntries(['S-107','S-108','S-117'].map(id=>{
    const p=document.querySelector('[data-cell-id="stream:'+id+'"] path[pointer-events="none"]');
    const start=p.getPointAtLength(0),end=p.getPointAtLength(p.getTotalLength());
    return [id,[start.x,start.y,end.x,end.y].map(n=>Math.round(n*100)/100)]}))`);
  const allPaths = () => evaluate(`Object.fromEntries([...document.querySelectorAll('[data-cell-id^="stream:"]')].map(e=>[e.getAttribute('data-cell-id'),e.querySelector('path[pointer-events="none"]')?.getAttribute('d')]))`);
  const originalEndpoints = await endpoints();
  const originalPaths = await allPaths();
  await evaluate("document.querySelector('.layer-controls .layer-row input[type=checkbox]').click()");
  await waitFor(() => evaluate("!document.querySelector('.layer-controls .layer-row input[type=checkbox]').checked"));
  await evaluate("document.querySelector('.layer-controls .layer-row input[type=checkbox]').click()");
  await waitFor(() => evaluate("document.querySelector('.layer-controls .layer-row input[type=checkbox]').checked"));
  await waitFor(async () => JSON.stringify(await endpoints()) === JSON.stringify(originalEndpoints), 10000);
  const restoredPaths = await allPaths();
  assert.deepEqual(restoredPaths, originalPaths, '设备图层恢复后物流走线发生变化');
  await evaluate("document.querySelector('.layer-controls summary').click()");
  await sleep(1200);
  await click('展开布局检查');
  await waitFor(() => evaluate("document.querySelector('.pfd-review .review-toggle')?.getAttribute('aria-expanded')==='true'"));
  await evaluate("(()=>{const f=window.fetch.bind(window);window.fetch=async(...args)=>{const r=await f(...args);if(String(args[0]).includes('/api/pfd/layout-review'))window.__restoredReview=await r.clone().json();return r}})()");
  await click('检查当前布局');
  const review = await waitFor(() => evaluate("[...document.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('未完成布局检查'))"), 60000);
  assert.match(review, /^检查完成/, review);
  assert.match(review, /0 项错误/, review);
  assert.deepEqual((await evaluate('window.__restoredReview'))?.findings?.filter(f=>f.severity==='ERROR'), []);
  await checkToolbar('查看检查结果');
  await click('收起布局检查');
  await click('整页显示');
  await waitFor(() => evaluate("!!document.querySelector('.canvas-frame.fit-sheet')"));
  await checkToolbar('整页显示');
  await click('满宽显示');
  await waitFor(() => evaluate("!document.querySelector('.canvas-frame.fit-sheet')"));
  await page.send('Emulation.setDeviceMetricsOverride', {width: 1280, height: 720, deviceScaleFactor: 1, mobile: false});
  await waitFor(() => evaluate('window.innerWidth===1280'));
  const frameHeight = await evaluate("document.querySelector('.canvas-frame').getBoundingClientRect().height");
  assert.ok(frameHeight >= 220, `参考信息挤占了画布空间：${frameHeight}`);
  // Simulate a browser which refuses the Fullscreen API and test its fallback.
  await evaluate("document.querySelector('.pfd-canvas-shell').requestFullscreen=()=>Promise.reject(Error('unsupported'))");
  await click('全屏 / 退出');
  await waitFor(() => evaluate("!!document.querySelector('.pfd-canvas-shell.fullscreen-fallback')"));
  const fullscreenSize = await evaluate("(()=>{const r=document.querySelector('.pfd-canvas-shell').getBoundingClientRect();return [r.x,r.y,r.width,r.height]})()");
  assert.deepEqual(fullscreenSize, [0, 0, 1280, 720]);
  await checkToolbar('全屏视图');
  if (process.env.ASPEN_TOOLBAR_SCREENSHOT) {
    await sleep(800);
    const screenshot = await page.send('Page.captureScreenshot', {format: 'png'});
    await writeFile(process.env.ASPEN_TOOLBAR_SCREENSHOT, Buffer.from(screenshot.data, 'base64'));
  }
  await click('全屏 / 退出');
  await waitFor(() => evaluate("!document.querySelector('.pfd-canvas-shell.fullscreen-fallback')"));
  await click('全屏 / 退出');
  await waitFor(() => evaluate("!!document.querySelector('.pfd-canvas-shell.fullscreen-fallback')"));
  await page.send('Input.dispatchKeyEvent', {type: 'keyDown', key: 'Escape', code: 'Escape', windowsVirtualKeyCode: 27});
  await page.send('Input.dispatchKeyEvent', {type: 'keyUp', key: 'Escape', code: 'Escape', windowsVirtualKeyCode: 27});
  await waitFor(() => evaluate("!document.querySelector('.pfd-canvas-shell.fullscreen-fallback')"));
  await page.send('Emulation.setDeviceMetricsOverride', {width: 1500, height: 1050, deviceScaleFactor: 1, mobile: false});
  await sleep(1200);
  const paths = await evaluate(`Object.fromEntries(['S-107','S-108','S-117'].map(id=>[id, document.querySelector('[data-cell-id="stream:'+id+'"] path[pointer-events="none"]')?.getAttribute('d')]))`);
  assert.equal((paths['S-117'].match(/\bM\b/g) || []).length, 3, 'S-117 与两条不相连物流的交叉处未形成断线');
  assert.doesNotMatch(paths['S-117'], /\b[ACQ]\b/, '参考断线被画成了跨线弧');
  console.log('REFERENCE-CROSSING-PATHS', JSON.stringify(paths));

  await click('图纸版本');
  await waitFor(() => evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
  const name = `客户参考入口验证 ${Date.now()}`;
  await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
  await click('保存图纸版本');
  const drawing = await waitFor(async () => (await api('/api/assets/drawing')).items.find(x => x.name === name));
  const saved = await api(`/api/assets/drawing/${drawing.id}/versions/1`);
  for (const key of ['case', 'positions', 'routes', 'annotations', 'symbols', 'mapping', 'label_offsets']) {
    assert.deepEqual(saved.snapshot[key], expected[key], `${key} 与内置参考图不一致`);
  }
  const pageId = saved.snapshot.drawing_book.active_id;
  const attached = await fetch(`${origin}/api/drawings/${drawing.id}/versions/1/input-sources/${pageId}/file`);
  if (attached.ok) assert.notDeepEqual(Buffer.from(await attached.arrayBuffer()), source, '错误归档了上一个流程的输入文件');
  else assert.equal(attached.status, 404);
  console.log(JSON.stringify({status: 'PASS', drawing: drawing.id, units: 9, streams: 31,
    toolbarOutsidePaper: true, zoomAndLayerControls: true, restoredEndpointCheck: review, replacementCancel: true,
    previousInputNotArchived: true, sourceFileStatus: attached.status}));
} finally {
  if (browser && child) {
    const exited = new Promise(resolve => child.once('exit', resolve));
    browser.send('Browser.close').catch(() => {});
    await Promise.race([exited, sleep(5000)]);
    if (child.exitCode === null) child.kill();
  }
  await rm(dir, {recursive: true, force: true});
}
