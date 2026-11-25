import {spawn} from 'node:child_process';
import {mkdtemp,readFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
if (process.env.ASPEN_TEST_ALLOW_WRITES !== '1' || !process.env.ASPEN_TEST_URL || new URL(process.env.ASPEN_TEST_URL).port === '3188' || !['127.0.0.1','localhost'].includes(new URL(process.env.ASPEN_TEST_URL).hostname)) throw new Error('Set ASPEN_TEST_URL to an isolated test service and ASPEN_TEST_ALLOW_WRITES=1; this script creates test drawings.');
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3285').replace(/\/$/,'');
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const dir=await mkdtemp(join(tmpdir(),'aspen-book-promotion-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('Timed out')}
async function api(path){const r=await fetch(origin+path);if(!r.ok)throw Error(`HTTP ${r.status}`);return r.json()}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id,timer=setTimeout(()=>{pending.delete(n);fail(Error('CDP timeout: '+method))},15000);pending.set(n,{done:v=>{clearTimeout(timer);done(v)},fail:e=>{clearTimeout(timer);fail(e)}});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
let child,browser;
try{
 const list=(await api('/api/assets/drawing')).items;
 let targetDrawing,before,source;
 for(const row of list.filter(x=>x.name.startsWith('合成支路草稿'))){const v=await api(`/api/assets/drawing/${row.id}?branch_model=1`);if(v.snapshot.case.schema_version==='0.3.0'&&!v.snapshot.pid){source=v;break}}
 assert.ok(source,'requires isolated synthetic PFD branch drawing');
 const snapshot=structuredClone(source.snapshot);delete snapshot.drawing_book;
 const name=`合成单图转图册 ${Date.now()}`;
 const response=await fetch(origin+'/api/assets/drawing?branch_model=1',{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify({name,snapshot})});
 assert.equal(response.status,201);before=await response.json();targetDrawing={id:before.id,name};
 child=spawn(chrome,['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
 const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
 browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const t=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json();const page=await cdp(t.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:1500,height:1050,deviceScaleFactor:1,mobile:false});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 const click=text=>evaluate(`[...document.querySelectorAll('button')].find(e=>e.textContent.trim()===${JSON.stringify(text)}&&!e.disabled)?.click()`);
 await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');
 await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(targetDrawing.name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(targetDrawing.name)}).parentElement.parentElement.querySelector('button').click()`);
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='确认替换')"));await click('确认替换');
 await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(targetDrawing.name)}`));
 await click('图册与图签');await click('从当前画布创建图册');
 await waitFor(()=>evaluate("!!document.querySelector('.book-graph[data-ready=true] [data-cell-id=\"junction:junction-ui\"]')"));
 await click('流程图');
 await waitFor(()=>evaluate("!!document.querySelector('[data-testid=graph] [data-cell-id^=\"unit:\"]')"));
 await sleep(800);
 const id=await evaluate("document.querySelector('[data-testid=graph] [data-cell-id^=\"unit:\"]').getAttribute('data-cell-id')");
 const selector=`[data-testid=graph] [data-cell-id=${JSON.stringify(id)}]`;
 const position=()=>evaluate(`(()=>{const e=document.querySelector(${JSON.stringify(selector)}),m=/translate\\(\\s*(-?[0-9.]+)[, ]+\\s*(-?[0-9.]+)/.exec(e?.getAttribute('transform')||'');return m?{x:+m[1],y:+m[2]}:null})()`);
 const beforeMove=await position();
 const point=await evaluate(`(()=>{const e=document.querySelector(${JSON.stringify(selector)}),r=e.getBoundingClientRect(),c=document.querySelector('[data-testid=graph]').getBoundingClientRect();for(let iy=1;iy<9;iy++)for(let ix=1;ix<9;ix++){const x=r.left+r.width*ix/10,y=r.top+r.height*iy/10;if(x>c.left+5&&x<c.right-5&&y>c.top+5&&y<c.bottom-5&&document.elementFromPoint(x,y)?.closest('[data-cell-id]')===e)return{x,y}}return null})()`);
 assert.ok(point,'无法点击转换后的设备');
 await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',...point});
 await page.send('Input.dispatchMouseEvent',{type:'mousePressed',...point,button:'left',buttons:1,clickCount:1});
 for(let i=1;i<=8;i++)await page.send('Input.dispatchMouseEvent',{type:'mouseMoved',x:point.x+35*i/8,y:point.y+20*i/8,button:'left',buttons:1});
 await page.send('Input.dispatchMouseEvent',{type:'mouseReleased',x:point.x+35,y:point.y+20,button:'left',buttons:0,clickCount:1});
 await sleep(700);const moved=await position();assert.notDeepEqual(moved,beforeMove,'转换图册后拖动失效');
 await click('保存图纸版本');
 const saved=await waitFor(async()=>{const d=await api(`/api/assets/drawing/${targetDrawing.id}?branch_model=1`);return d.version===before.version+1?d:null});
 assert.equal(saved.snapshot.drawing_book.sheets[0].id,'sheet-1');assert.deepEqual(saved.snapshot.positions[id],moved);assert.deepEqual(saved.snapshot.drawing_book.sheets[0].snapshot.positions[id],moved);assert.deepEqual(saved.snapshot.case,before.snapshot.case);
 assert.deepEqual(saved.snapshot.drawing_book.sheets[0].snapshot.case,before.snapshot.case);
 assert.deepEqual((await api(`/api/assets/drawing/${targetDrawing.id}/versions/${before.version}?branch_model=1`)).snapshot,before.snapshot);
 console.log(JSON.stringify({status:'PASS',version:saved.version,branchBookPromotion:true,oldVersionPreserved:true,junctionVisible:true,dragAfterPromotion:true}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
