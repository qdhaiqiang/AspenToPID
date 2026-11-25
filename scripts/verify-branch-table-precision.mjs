// Synthetic 26-stream branch table pagination and complete CSV export.
import {spawn,execFileSync} from 'node:child_process';
import {mkdtemp,readFile,writeFile,rm,readdir} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
const chrome=process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190/').replace(/\/$/,'');
const editComposition=process.env.ASPEN_COMPOSITION_EDIT==='1';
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
 const name=`合成支路草稿 ${Date.now()}`;
 await click('图纸版本');
 await waitFor(()=>evaluate("!![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input')"));
 await evaluate(`(()=>{const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}))})()`);
 await click('保存图纸版本');
 const row=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 const before=await api(`/api/assets/drawing/${row.id}/versions/1`);

 const seed=structuredClone(before.snapshot);
 const extra=Array.from({length:23},(_,i)=>({id:`c${String(i+1).padStart(2,'0')}`,name:`合成组分 ${i+1}`,cas:null}));
 seed.case.components.push(...extra);
 seed.drawing_book.sheets.find(s=>s.id===seed.drawing_book.active_id).snapshot.case.components.push(...structuredClone(extra));
 const saved=await fetch(`${origin}/api/assets/drawing/${row.id}/versions`,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({expected_version:1,snapshot:seed,message:'合成组分分页'})});
 assert.equal(saved.status,201,await saved.clone().text());
 const v2=await api(`/api/assets/drawing/${row.id}/versions/2`);
 const source={origin:'manual',source_reference:'合成分页依据'}, fields={name:source,from:source,to:source,mass_flow_kg_h:source,mass_fractions:source};
 const junction={id:'component-j',name:'合成组分连接点',source:{origin:'unknown',source_reference:null},ports:[{id:'in',direction:'in'},{id:'a',direction:'out'},{id:'b',direction:'out'}]};
 const fractions={methanol:0.5,water:0.5};
 const stream=(id,port,to,flow)=>({id,name:id,from:{junction_id:'component-j',port_id:port},to,temperature_k:null,pressure_pa_abs:null,mass_flow_kg_h:flow,mass_fractions:fractions,field_provenance:fields});
 const operations=[{action:'add-junction',junction},{action:'reconnect',stream_id:'feed',side:'to',endpoint:{junction_id:'component-j',port_id:'in'},reason:'合成依据'},
  {action:'add-stream',stream:stream('component-a','a',{unit_id:'column-01',port_id:'feed'},100)},
  {action:'add-stream',stream:stream('component-b','b',null,0)}];

 const precise={methanol:0.12345678901234566,water:0.8765432109876543};
 const events=[{kind:'apply',operations},{kind:'apply',operations:[{action:'change-stream-composition',id:'feed',fractions:precise,reason:'合成高精度组成'},
  {action:'change-stream-condition',id:'feed',field:'temperature_k',value:320.1234567890123,reason:'合成高精度温度'},
  {action:'change-stream-condition',id:'feed',field:'pressure_pa_abs',value:101325.123456789,reason:'合成绝压'},
  {action:'change-stream-flow',id:'feed',value:5e-324,reason:'合成极小流量'}]}];
 const save=await fetch(`${origin}/api/drawings/${row.id}/versions/2/branch-drafts`,{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify({page_id:v2.snapshot.drawing_book.active_id,client_draft_id:crypto.randomUUID(),name:'高精度草稿',events})});
 assert.equal(save.status,201,await save.clone().text());const record=await save.json();
 await click('刷新图纸列表');await waitFor(()=>evaluate(`[...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(name)})`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(name)}).parentElement.parentElement.querySelector('button').click()`);
 await sleep(200);await click('确认替换');await sleep(200);await click('绘图依据');await openSummary('支路临时预览');
 await click('刷新支路草稿列表');await waitFor(()=>evaluate("document.body.innerText.includes('高精度草稿')"));await click('预览草稿表格');
 await waitFor(()=>evaluate("document.body.innerText.includes('0.12345678901234566') && document.body.innerText.includes('合成高精度组成')"));
 assert.ok(await evaluate("document.body.innerText.includes('非源文件原始文本')"));
 assert.ok(await evaluate("[...document.querySelectorAll('.basis-table td.fraction-cell')].some(e=>e.textContent.includes('0.12345678901234566') && e.getBoundingClientRect().width>=240)"));
 assert.ok(await evaluate("[...document.querySelectorAll('.basis-table td.numeric-cell')].some(e=>e.textContent.includes('320.1234567890123') && e.getBoundingClientRect().width>=150 && getComputedStyle(e).whiteSpace==='nowrap')"));
 const url=`/api/drawings/${row.id}/branch-drafts/${record.id}/tables-preview`, report=await api(url);
 const feed=report.streams.rows.find(s=>s.id==='feed');assert.equal(report.projection_version,'8-preview-branch');
 assert.ok(feed.mass_fractions.includes('0.12345678901234566')&&feed.mass_fractions.includes('0.8765432109876543'));
 assert.equal(feed.fractions_source,'人工填写 · 合成高精度组成');assert.equal(feed.temperature_k,320.1234567890123);assert.equal(feed.pressure_pa_abs,101325.123456789);assert.equal(feed.mass_flow_kg_h,5e-324);
 assert.ok(feed.undeclared_components.includes('c01')&&feed.undeclared_components.includes('c23'));assert.ok(await evaluate("document.body.innerText.includes('未声明组分') && document.body.innerText.includes('c23')"));
 for(const path of [url+'/streams/csv',url+'.xlsx']){const r=await fetch(origin+path);assert.equal(r.status,200);assert.equal(r.headers.get('x-aspen-projection-version'),'8-preview-branch');if(path.endsWith('.xlsx'))assert.equal(r.headers.get('x-aspen-workbook-version'),'4')}
 await browser.send('Browser.setDownloadBehavior',{behavior:'allow',downloadPath:dir});
 await evaluate("[...document.querySelectorAll('a')].find(e=>e.textContent==='下载草稿物流 CSV').click()");
 const csvFile=await waitFor(async()=>(await readdir(dir)).find(n=>n==='branch-draft-preview-streams.csv'));const csv=await readFile(join(dir,csvFile),'utf8');
 assert.ok(csv.includes('0.12345678901234566')&&csv.includes('0.8765432109876543')&&csv.includes('合成高精度组成')&&csv.includes('未声明组分')&&csv.includes('c23'));
 await evaluate("[...document.querySelectorAll('a')].find(e=>e.textContent==='下载草稿 Excel').click()");
 const excelFile=await waitFor(async()=>(await readdir(dir)).find(n=>n==='branch-draft-preview.xlsx'));
 if(process.env.ASPEN_KEEP_TEST_XLSX)await writeFile(process.env.ASPEN_KEEP_TEST_XLSX,await readFile(join(dir,excelFile)));
 const xml=execFileSync('python3',['-c',"import sys,zipfile; z=zipfile.ZipFile(sys.argv[1]); print(z.read('xl/sharedStrings.xml').decode())",join(dir,excelFile)],{encoding:'utf8'});
 assert.ok(xml.includes('0.12345678901234566')&&xml.includes('0.8765432109876543')&&xml.includes('组分精度')&&xml.includes('8-preview-branch'));
 const cells=JSON.parse(execFileSync('python3',['-c',`import sys,zipfile,xml.etree.ElementTree as E,json
z=zipfile.ZipFile(sys.argv[1]);n={'x':'http://schemas.openxmlformats.org/spreadsheetml/2006/main'}
s=[''.join(i.itertext()) for i in E.fromstring(z.read('xl/sharedStrings.xml')).findall('x:si',n)]
r=E.fromstring(z.read('xl/worksheets/sheet3.xml'));out={}
for c in r.findall('.//x:c',n):
 if c.get('r') in ('F5','G5','H5'):
  v=c.find('x:v',n).text;t=c.get('t','n');out[c.get('r')]={'type':t,'value':s[int(v)] if t=='s' else v}
print(json.dumps(out))`,join(dir,excelFile)],{encoding:'utf8'}));
 assert.equal(cells.F5.type,'s');assert.equal(Number(cells.F5.value),320.1234567890123);
 assert.equal(cells.G5.type,'n');assert.equal(Number(cells.G5.value),101325.123456789);
 assert.equal(cells.H5.type,'s');assert.equal(Number(cells.H5.value),5e-324);
 assert.ok(xml.includes('Excel 数值类型')&&xml.includes('工作簿格式')&&xml.includes('未声明组分')&&xml.includes('c23'));
 const after=await api(`/api/assets/drawing/${row.id}`);assert.equal(after.version,2);assert.deepEqual(after.snapshot,v2.snapshot);
 await evaluate("[...document.querySelectorAll('.branch-staged h4')].find(e=>e.textContent==='支路草稿物流表（预览）').parentElement.scrollIntoView({block:'start'})");await sleep(300);
 const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-precision-table.png',Buffer.from(screenshot.data,'base64'));
 await evaluate("document.querySelector('.branch-staged .basis-table-scroll').scrollLeft=100000");await sleep(200);const missingImage=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-undeclared-table.png',Buffer.from(missingImage.data,'base64'));
 console.log(JSON.stringify({status:'PASS',projection:report.projection_version,source:feed.fractions_source,webCsvExcel:'stored fraction digits',excelCellTypes:'high precision and subnormal text; ordinary numeric',screenshot:'/tmp/aspen-precision-table.png',note:'values reflect stored binary numbers; original source text not reconstructed'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
