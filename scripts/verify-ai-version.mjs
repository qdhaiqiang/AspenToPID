// Verify that an outdated server cannot accept model proposals from the new UI.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
if(!process.env.ASPEN_TEST_URL)throw Error('请指定已配置模型的隔离测试服务 ASPEN_TEST_URL');
const origin=process.env.ASPEN_TEST_URL.replace(/\/$/,''),dir=await mkdtemp(join(tmpdir(),'aspen-ai-version-'));
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const end=Date.now()+timeout;while(Date.now()<end){try{const v=await fn();if(v)return v}catch{}await sleep(100)}throw Error('Timed out waiting for browser state')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;pending.set(n,{done,fail});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data),p=pending.get(m.id);if(!p)return;pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
let child,browser;
try{
 const status=await (await fetch(origin+'/api/ai/status')).json();assert.equal(status.enabled,true);assert.equal(status.proposal_validation_version,3);
 child=spawn(process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
 const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);
 browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const target=await(await fetch(`http://127.0.0.1:${port}/json/new?about:blank`,{method:'PUT'})).json(),page=await cdp(target.webSocketDebuggerUrl);
 await page.send('Page.enable');
 await page.send('Page.addScriptToEvaluateOnNewDocument',{source:`(()=>{const original=window.fetch.bind(window);window.__aiCalls=0;window.fetch=async(...args)=>{const response=await original(...args);const url=String(args[0]);if(url.includes('/api/ai/proposal'))window.__aiCalls++;if(window.location.hash==='#old'&&url.includes('/api/ai/status')){const body=await response.clone().json();delete body.proposal_validation_version;return new Response(JSON.stringify(body),{status:response.status,headers:{'Content-Type':'application/json'}})}return response}})()`});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 async function open(hash){
  await page.send('Page.navigate',{url:origin+'/'+(hash?'?old=1'+hash:'')});
  await waitFor(()=>evaluate(`window.location.hash===${JSON.stringify(hash)} && document.readyState==='complete' && !!document.querySelector('.titlebar-document')`));
  await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent.includes('AI 自然语言改图')&&!b.disabled)"));
  await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent.includes('AI 自然语言改图')&&!b.disabled).click()");
  await waitFor(()=>evaluate("!!document.querySelector('#proposal-command')"));
  await evaluate("(()=>{const e=document.querySelector('#proposal-command');Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype,'value').set.call(e,'把设备 T-101 向右移动 50');e.dispatchEvent(new Event('input',{bubbles:true}))})()");
 }
 await open('');await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='发送给模型'&&!b.disabled)"));
 await open('#old');await waitFor(()=>evaluate("document.querySelector('.chat-subtitle')?.textContent.includes('模型服务版本过旧')"));
 assert.equal(await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent==='发送给模型').disabled"),true);
 await waitFor(()=>evaluate("!![...document.querySelectorAll('button')].find(b=>b.textContent==='本地生成提案'&&!b.disabled)"));
 assert.equal(await evaluate("[...document.querySelectorAll('button')].find(b=>b.textContent==='本地生成提案').disabled"),false);
 assert.equal(await evaluate('window.__aiCalls'),0);
 console.log('PASS: 新服务可用，旧服务被阻止，仍可使用本地规则');
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
