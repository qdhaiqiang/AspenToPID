// Safari WebDriver checks real filesystem CSV input; no OS file dialog or engineering approval is implied.
import { spawn } from 'node:child_process';
import { mkdtemp, writeFile, rm } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import assert from 'node:assert/strict';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190').replace(/\/$/,'');
const driverOrigin='http://127.0.0.1:4921',work=await mkdtemp(join(tmpdir(),'aspen-safari-test-'));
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
 const name=`Safari 合成导入 ${Date.now()}`;
 await click('图纸版本');await waitFor(()=>evaluate("return !![...document.querySelectorAll('label')].find(e=>e.textContent.trim()==='图纸名称')?.querySelector('input');"));
 await evaluate(`const e=[...document.querySelectorAll('label')].find(x=>x.textContent.trim()==='图纸名称').querySelector('input');Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(e,${JSON.stringify(name)});e.dispatchEvent(new Event('input',{bubbles:true}));return e.value;`);
 await click('保存图纸版本');const row=await waitFor(async()=>(await api('/api/assets/drawing')).items.find(x=>x.name===name));
 const before=await api(`/api/assets/drawing/${row.id}/versions/1`);
 await click('绘图依据');await waitFor(()=>evaluate("return document.body.innerText.includes('导入物流 CSV');"));
 await evaluate("const s=[...document.querySelectorAll('summary')].find(e=>e.textContent.trim().startsWith('导入物流 CSV'));if(!s.parentElement.open)s.click();return true;");
 const bad=join(work,'bad.csv'),good=join(work,'valid.csv');
 await writeFile(bad,'stream_id,mass_fraction:methanol,mass_fraction:water\nfeed,1e-999,1\n');
 await writeFile(good,'stream_id,temperature_C\nfeed,25\n');
 async function upload(path){const found=await request('POST',base+'/element',{using:'css selector',value:'input[accept=".csv,text/csv"]'});const id=found['element-6066-11e4-a52e-4f735466cecf'];await request('POST',base+`/element/${id}/value`,{text:path,value:[path]});}
 await upload(bad);await waitFor(()=>evaluate("return document.body.innerText.includes('数值溢出、非零下溢或超出安全整数范围');"));
 assert.equal(await evaluate("return !![...document.querySelectorAll('button')].find(b=>b.textContent.trim()==='确认应用 CSV 到草稿');"),false);
 await upload(good);await waitFor(()=>evaluate("return document.body.innerText.includes('298.15') && document.body.innerText.includes('确认应用 CSV 到草稿');"));
 await click('确认应用 CSV 到草稿');await waitFor(()=>evaluate("return document.body.innerText.includes('CSV 已应用到草稿');"));
 await click('图纸版本');await sleep(300);await click('保存图纸版本');await waitFor(async()=>(await api(`/api/assets/drawing/${row.id}`)).version===2);
 const saved=await api(`/api/assets/drawing/${row.id}/versions/2`),feed=saved.snapshot.case.streams.find(s=>s.id==='feed');
 assert.equal(feed.temperature_k,298.15);assert.match(feed.field_provenance.temperature_k.source_reference,/CSV 第 2 行/);
 assert.deepEqual((await api(`/api/assets/drawing/${row.id}/versions/1`)).snapshot,before.snapshot);
 await click('流程图');await sleep(700);await click('检查当前布局');
 const review=await waitFor(()=>evaluate("return [...document.querySelectorAll('.pfd-review [role=status]')].map(e=>e.textContent).find(t=>t.includes('检查完成')||t.includes('未完成布局检查')||t.includes('请重新检查'));"));
 const screenshot=await request('GET',base+'/screenshot');await writeFile('/tmp/aspen-safari-csv.png',Buffer.from(screenshot,'base64'));
 console.log(JSON.stringify({status:'PASS',browser:result.capabilities.browserVersion,drawing:row.id,invalid:'nonzero underflow rejected',valid:'25 C → 298.15 K',source:'CSV row 2',review,screenshot:'/tmp/aspen-safari-csv.png',nativePicker:'not exercised'}));
}finally{if(session)try{await request('DELETE',`/session/${session}`,undefined,10000)}catch{};if(driver&&driver.exitCode===null)driver.kill();await rm(work,{recursive:true,force:true})}
