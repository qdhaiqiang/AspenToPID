// Safari checks shared-book file input; optional actual download uses a unique name. No OS picker is exercised.
import { spawn } from 'node:child_process';
import { mkdtemp, writeFile, readFile, rm } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir, homedir } from 'node:os';
import assert from 'node:assert/strict';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190').replace(/\/$/,'');
const driverOrigin='http://127.0.0.1:4921',work=await mkdtemp(join(tmpdir(),'aspen-safari-test-'));
const large=process.env.ASPEN_LARGE_BOOK_TEST==='1', realDownload=process.env.ASPEN_SAFARI_DOWNLOAD==='1';
const downloadName=`codex-aspen-test-${crypto.randomUUID()}.json`,downloadPath=join(homedir(),'Downloads',downloadName);let downloadedByTest=false;
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const end=Date.now()+timeout;let error;while(Date.now()<end){try{const x=await fn();if(x)return x}catch(e){error=e}await sleep(150)}throw error||Error('Timed out waiting for Safari state')}
async function request(method,path,body,timeout=15000){const response=await fetch(driverOrigin+path,{method,headers:{'content-type':'application/json'},...(body===undefined?{}:{body:JSON.stringify(body)}),signal:AbortSignal.timeout(timeout)});const data=await response.json();if(!response.ok)throw Error(`${response.status}: ${JSON.stringify(data)}`);return data.value}
async function api(path){const r=await fetch(origin+path);if(!r.ok)throw Error(`HTTP ${r.status}`);return r.json()}
let driver,session;
try{
 driver=spawn('/usr/bin/safaridriver',['-p','4921'],{stdio:'ignore'});
 await waitFor(async()=>{try{await request('GET','/status');return true}catch{return false}},10000);
 const result=await request('POST','/session',{capabilities:{alwaysMatch:{browserName:'safari'}}},45000);session=result.sessionId;
 const base=`/session/${session}`;
 await request('POST',base+'/window/rect',{width:1500,height:1050,x:0,y:0});
 await request('POST',base+'/url',{url:origin+'/'});
 const evaluate=async script=>request('POST',base+'/execute/sync',{script, args:[]});
 const click=async text=>evaluate(`const b=[...document.querySelectorAll('button')].find(e=>e.textContent.trim()===${JSON.stringify(text)}&&!e.disabled);if(b)b.click();return !!b;`);
 await waitFor(()=>evaluate('return document.querySelectorAll(\'.x6-node[data-cell-id^="unit:"]\').length===5;'));
 const name=`Safari 合成基础 ${Date.now()}`;
 await click('图纸版本');await waitFor(()=>evaluate("return !![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input');"));
 await evaluate(`const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}));return e.value;`);
 await click('保存图纸版本');const row=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 const saved=await api(`/api/assets/drawing/${row.id}`),snapshot=structuredClone(saved.snapshot),original=snapshot.drawing_book.sheets[0];
 if(large){const notes='synthetic test data '.repeat(2600);snapshot.case.provenance.notes=notes;original.snapshot.case.provenance.notes=notes}
 const pageCount=large?20:2;
 for(let i=1;i<pageCount;i++){const page=structuredClone(original);page.id=`safari-page-${i+1}`;page.title=`Safari 合成图页 ${i+1}`;snapshot.drawing_book.sheets.push(page)}
 const assignments=Object.fromEntries(snapshot.drawing_book.sheets.map((s,i)=>[s.id,large&&i>=10?'safari-model-b':'safari-model-a'])),sharedName=`Safari 共享图册 ${Date.now()}`;
 const response=await fetch(origin+'/api/assets/drawing',{method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify({name:sharedName,snapshot,shared_assignments:assignments})});assert.equal(response.status,201,await response.clone().text());const source=await response.json();
 await click('刷新图纸列表');await waitFor(()=>evaluate(`return [...document.querySelectorAll('strong')].some(e=>e.textContent===${JSON.stringify(sharedName)});`));
 await evaluate(`[...document.querySelectorAll('strong')].find(e=>e.textContent===${JSON.stringify(sharedName)}).parentElement.parentElement.querySelector('button').click();return true;`);
 await sleep(200);await click('确认替换');await waitFor(()=>evaluate(`return document.querySelector('.titlebar-document')?.textContent===${JSON.stringify(sharedName)};`));
 await click('图册与图签');await waitFor(()=>evaluate("return !![...document.querySelectorAll('button')].find(e=>e.textContent==='下载图册文件');"));
 await evaluate(`const create=URL.createObjectURL.bind(URL),click=HTMLAnchorElement.prototype.click;URL.createObjectURL=function(b){b.text().then(t=>window.__aspenBookText=t);return create(b)};HTMLAnchorElement.prototype.click=function(){if(this.download==='aspen-drawing-book.json'){if(!${realDownload})return;this.download=${JSON.stringify(downloadName)}}return click.call(this)};return true;`);
 await click('下载图册文件');const text=await waitFor(()=>evaluate('return window.__aspenBookText;'));const exported=JSON.parse(text);
 assert.equal(exported.format,'aspen-drawing-book/v2');assert.deepEqual(exported.page_models,assignments);assert.equal(exported.book.sheets.length,pageCount);if(large)assert.ok(Buffer.byteLength(text)>1024*1024);
 if(realDownload){const bytes=await waitFor(async()=>{try{return await readFile(downloadPath)}catch{return null}},30000);assert.deepEqual(bytes,Buffer.from(text));downloadedByTest=true;}
 const filepath=realDownload?downloadPath:join(work,'book.json');if(!realDownload)await writeFile(filepath,text);
 const found=await request('POST',base+'/element',{using:'css selector',value:'.book-workspace label.upload-button input[type=file]'}),id=found['element-6066-11e4-a52e-4f735466cecf'];
 await request('POST',base+`/element/${id}/value`,{text:filepath,value:[filepath]});
 const alert=await waitFor(async()=>{try{return await request('GET',base+'/alert/text')}catch{return null}});assert.match(alert,/替换当前工作区中未保存的图册草稿/);await request('POST',base+'/alert/accept',{});
 await waitFor(()=>evaluate("return document.body.innerText.includes('核对导入的共享分组');"));
 const display=await evaluate('return document.body.innerText;');for(const [page,model] of Object.entries(assignments))assert.ok(display.includes(`${page} → ${model}`));
 await click('确认保留共享分组');await waitFor(()=>evaluate("return document.body.innerText.includes('当前选择：保留共享分组');"));
 const beforeImport=new Set((await api('/api/assets/drawing')).items.map(x=>x.id));await click('保存图纸版本');
 const imported=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>!beforeImport.has(x.id)));
 const reopened=await api(`/api/assets/drawing/${imported.id}`);assert.deepEqual(reopened.shared_model.page_models,assignments);assert.deepEqual(reopened.snapshot.drawing_book.sheets,exported.book.sheets);
 assert.equal((await api(`/api/assets/drawing/${source.id}`)).version,1);
 await click('流程图');await sleep(700);await click('检查当前布局');
 const review=await waitFor(()=>evaluate("return [...document.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('未完成布局检查')||t.includes('请重新检查'));"));
 const screenshot=await request('GET',base+'/screenshot');await writeFile('/tmp/aspen-safari-shared-book.png',Buffer.from(screenshot,'base64'));
 console.log(JSON.stringify({status:'PASS',browser:result.capabilities.browserVersion,source:source.id,imported:imported.id,pages:pageCount,bytes:Buffer.byteLength(text),review,screenshot:'/tmp/aspen-safari-shared-book.png',download:realDownload?'actual Safari download matches Blob':'captured Blob; not a browser download',nativePicker:'not exercised'}));
}finally{if(session)try{await request('DELETE',`/session/${session}`,undefined,10000)}catch{};if(driver&&driver.exitCode===null)driver.kill();if(downloadedByTest)await rm(downloadPath);await rm(work,{recursive:true,force:true})}
