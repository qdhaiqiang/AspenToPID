// Remote model browser integration with synthetic data only.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {resolve,join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190').replace(/\/$/,'');
if(process.env.ASPEN_TEST_ALLOW_WRITES!=='1'||!process.env.ASPEN_TEST_URL||new URL(origin).port==='3188'||!['127.0.0.1','localhost'].includes(new URL(origin).hostname))throw Error('须显式指定隔离服务；该测试复制参考图');
const dir=await mkdtemp(join(tmpdir(),'aspen-e2e-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const v=await fn();if(v)return v}catch(e){error=e}await sleep(100)}throw error||Error('Timed out waiting for browser state')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;const timer=setTimeout(()=>{pending.delete(n);fail(Error(`CDP ${method} timed out`))},15000);pending.set(n,{done:value=>{clearTimeout(timer);done(value)},fail:error=>{clearTimeout(timer);fail(error)}});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);if(!p)return;pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
async function api(path,options){const r=await fetch(origin+path,options);if(!r.ok)throw Error(`HTTP ${r.status}: ${await r.text()}`);return r.json()}
const post=body=>({method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify(body)});
let child,browser;
try{
 child=spawn(chrome,['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
 const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
 browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(origin)}`,{method:'PUT'})).json(),page=await cdp(target.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:Number(process.env.ASPEN_TEST_WIDTH||1500),height:Number(process.env.ASPEN_TEST_HEIGHT||1050),deviceScaleFactor:1,mobile:false});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 const click=text=>evaluate(`[...document.querySelectorAll('button')].find(e=>e.textContent.trim()===${JSON.stringify(text)}&&!e.disabled)?.click()`);
 await waitFor(()=>evaluate("!!document.querySelector('input[type=file]')"));await evaluate("window.confirm=()=>true");
 const sourceOrigin=(process.env.ASPEN_SOURCE_URL||'http://127.0.0.1:3188').replace(/\/$/,'');
 if(!['127.0.0.1','localhost'].includes(new URL(sourceOrigin).hostname))throw Error('源服务须为本机');
 const sourceResponse=await fetch(sourceOrigin+'/api/assets/drawing/0ceaa016-c681-44c9-8165-0eea5021689e');assert.ok(sourceResponse.ok);const source=await sourceResponse.json();
 const name=`隔离编号避让 ${Date.now()}`,created=await api('/api/assets/drawing',post({name,snapshot:source.snapshot}));
 assert.deepEqual(created.snapshot.case,source.snapshot.case);assert.deepEqual(created.snapshot.routes,source.snapshot.routes);
 await evaluate("(()=>{if(window.__blockAI)return;window.__blockAI=true;const f=window.fetch.bind(window);window.fetch=(...a)=>{if(String(a[0]).includes('/api/ai/'))throw Error('参考图不得发送模型');return f(...a)}})()");
 if(process.env.ASPEN_LARGE_FONT==='1')await evaluate("(()=>{const s=document.createElement('style');s.textContent='.x6-edge-label text { font-size: 14px !important; }';document.head.appendChild(s)})()");
 const entries=[{name,units:9,streams:31,tags:['101','103','109','111','123'],annotation:true}];
 for(const item of entries){
  await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(item.name)})`));
  await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(item.name)}).parentElement.parentElement.querySelector('button').click()`);
  const state=await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(item.name)}?'opened':([...document.querySelectorAll('button')].some(e=>e.textContent==='确认替换')?'confirm':null)`));if(state==='confirm')await click('确认替换');
  await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(item.name)}`));await click('流程图');
  await waitFor(()=>evaluate(`document.querySelectorAll('[data-cell-id^="unit:"]').length===${item.units} && document.querySelectorAll('[data-cell-id^="stream:"]').length===${item.streams}`),60000);
  const streamText=await evaluate("[...document.querySelectorAll('[data-cell-id^=\"stream:\"]')].map(e=>e.textContent)");
  for(const tag of item.tags)assert.ok(streamText.some(x=>x.includes(tag)),`${item.name} 缺少 ${tag}`);
  if(item.annotation)assert.ok(await evaluate("document.querySelectorAll('[data-cell-id^=\"annotation:\"]').length>=8"));
  if(item.annotation){const text=await evaluate("[...document.querySelectorAll('[data-cell-id^=\"annotation:\"]')].map(e=>e.textContent).join(' ')");for(const required of ['FEED','DIST','BOTTOM','静态快照','非间歇实测'])assert.ok(text.includes(required),`模拟对照说明缺少 ${required}`);}
  if(item.annotation){
   const transform=await evaluate("document.querySelector('[data-cell-id=\"unit:E-102\"]').getAttribute('transform')");const xy=/translate\(\s*(-?[0-9.]+)[, ]+\s*(-?[0-9.]+)/.exec(transform);assert.ok(xy&&Math.abs(+xy[1]-918)<.01&&Math.abs(+xy[2]-370)<.01,'E-102 未显示 V5 位置');
   await evaluate("(()=>{if(window.__savedReviewWrapped)return;window.__savedReviewWrapped=true;const f=window.fetch.bind(window);window.fetch=async(...args)=>{const r=await f(...args);if(String(args[0]).includes('/api/pfd/layout-review')){window.__savedSpec=JSON.parse(args[1].body);window.__savedReport=await r.clone().json();if(window.__simulateOldLayout){delete window.__savedReport.metrics.unit_port_labels_checked;return new Response(JSON.stringify(window.__savedReport),{status:r.status,headers:r.headers})}if(window.__simulateIncompleteLayout){window.__savedReport.metrics.unit_port_labels_complete=false;if(window.__simulateIncompleteLayout===2)window.__savedReport.findings.push({code:'UNIT_NAME_PORT_CHECK_INCOMPLETE',severity:'ERROR',message:'检查超出处理上限',fix:'请拆分图页',objects:[]});return new Response(JSON.stringify(window.__savedReport),{status:r.status,headers:r.headers})}}return r}})()");
   await sleep(2500);await waitFor(()=>evaluate("!![...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled)"));await evaluate("[...document.querySelectorAll('.pfd-review button')].find(b=>b.textContent==='检查当前布局'&&!b.disabled).click()");await sleep(300);
   const review=await waitFor(()=>evaluate("[...document.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('检查失败')||t.includes('请重新检查'))"),60000);assert.ok(review.includes('0 项错误'),`V5 图面检查未通过：${review}`);console.log(JSON.stringify({reference:item.name,review}));const report=await evaluate('window.__savedReport');assert.ok(!report.findings.some(f=>f.code==='LABEL_BOX'&&f.message.includes("'113'")&&f.objects.includes('boundary:in:S-127')),'113 仍碰触输入符号');
   const badge=await evaluate(`(()=>{const e=document.querySelector('[data-cell-id="stream:S-113"]'),g=e.querySelector('.x6-edge-label[data-index="1"]'),body=g.querySelector('rect'),lead=g.querySelector('line'),path=e.querySelector('path[pointer-events="none"]');const point=new DOMPoint(+lead.getAttribute('x1'),+lead.getAttribute('y1')).matrixTransform(lead.getScreenCTM()),m=path.getScreenCTM(),len=path.getTotalLength();let distance=Infinity;for(let i=0;i<=500;i++){let p=path.getPointAtLength(len*i/500).matrixTransform(m);distance=Math.min(distance,Math.hypot(point.x-p.x,point.y-p.y))}return {side:+body.getAttribute('y'),lead:+lead.getAttribute('y2'),distance}})()`);
   assert.ok(badge.side>0&&badge.lead>0&&badge.distance<3,`113 编号引线没有附着原物流: ${JSON.stringify(badge)}`);console.log('BADGE_RESULT',JSON.stringify(badge));await writeFile(`/tmp/aspen-${item.annotation?'comparison-v2':'reference-v5'}-${process.env.ASPEN_TEST_OUTPUT_SUFFIX||'main'}-review.json`,JSON.stringify({report,spec:await evaluate('window.__savedSpec')},null,2));
   await evaluate("document.querySelector('.pfd-review').style.display='none'");await click('整页显示');await sleep(1000);await writeFile(`/tmp/aspen-${item.annotation?'comparison-v2':'reference-v5'}-${process.env.ASPEN_TEST_OUTPUT_SUFFIX||'workspace'}.png`,Buffer.from((await page.send('Page.captureScreenshot',{format:'png'})).data,'base64'));
   const clip=await evaluate(`(()=>{const a=document.querySelector('[data-cell-id="stream:S-113"]').getBoundingClientRect(),b=document.querySelector('[data-cell-id="boundary:in:S-127"]').getBoundingClientRect(),x=Math.max(0,Math.min(a.left,b.left)-25),y=Math.max(0,Math.min(a.top,b.top)-25),right=Math.min(innerWidth,Math.max(a.right,b.right)+25),bottom=Math.min(innerHeight,Math.max(a.bottom,b.bottom)+25);return {x,y,width:right-x,height:bottom-y,scale:2}})()`);
   await writeFile(`/tmp/aspen-badge-113-detail-${process.env.ASPEN_LARGE_FONT==='1'?'large':'normal'}.png`,Buffer.from((await page.send('Page.captureScreenshot',{format:'png',clip})).data,'base64'));
   const saved=await api(`/api/assets/drawing/${created.id}`);assert.deepEqual(saved.snapshot.case,source.snapshot.case);assert.deepEqual(saved.snapshot.routes,source.snapshot.routes);assert.deepEqual(saved.snapshot.positions,source.snapshot.positions);
   await page.send('Page.reload');await waitFor(()=>evaluate("!!document.querySelector('.titlebar-document')"));await click('图纸版本');await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(e=>e.textContent==='确认替换')"));await click('确认替换');await waitFor(()=>evaluate(`document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(name)}`));await click('流程图');await waitFor(()=>evaluate("!!document.querySelector('[data-cell-id=\"stream:S-113\"] .x6-edge-label[data-index=\"1\"] rect')"));await sleep(2500);
   assert.equal(await evaluate("+document.querySelector('[data-cell-id=\"stream:S-113\"] .x6-edge-label[data-index=\"1\"] rect').getAttribute('y')"),8,'重开后编号未在另一侧');
  }
  await sleep(300);console.log(JSON.stringify({name:item.name,units:item.units,streams:item.streams,tags:item.tags,status:'opened'}));
 }
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
