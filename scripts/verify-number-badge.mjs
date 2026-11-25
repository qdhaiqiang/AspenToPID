// Real browser/X6 geometry check using only a synthetic line and obstacle.
import {spawn} from 'node:child_process';
import {mkdtemp,readFile,rm,writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import assert from 'node:assert/strict';
const origin=(process.env.ASPEN_TEST_URL||'http://127.0.0.1:3190').replace(/\/$/,'');
const dir=await mkdtemp(join(tmpdir(),'aspen-badge-')),sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function waitFor(fn,timeout=30000){const end=Date.now()+timeout;while(Date.now()<end){try{const v=await fn();if(v)return v}catch{}await sleep(100)}throw Error('browser timeout')}
function cdp(url){return new Promise((resolve,reject)=>{const ws=new WebSocket(url),pending=new Map();let id=0;ws.onerror=reject;ws.onopen=()=>resolve({send(method,params={}){return new Promise((done,fail)=>{const n=++id;pending.set(n,{done,fail});ws.send(JSON.stringify({id:n,method,params}))})}});ws.onmessage=({data})=>{const m=JSON.parse(data);if(!m.id)return;const p=pending.get(m.id);pending.delete(m.id);m.error?p.fail(Error(m.error.message)):p.done(m.result)}})}
let child,browser;
try{
 child=spawn(process.env.CHROME_BIN||'/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',['--headless=new','--no-first-run','--no-default-browser-check','--disable-gpu','--remote-debugging-port=0',`--user-data-dir=${join(dir,'profile')}`],{stdio:'ignore'});
 const port=await waitFor(async()=>(await readFile(join(dir,'profile','DevToolsActivePort'),'utf8')).trim().split('\n')[0]);browser=await cdp((await(await fetch(`http://127.0.0.1:${port}/json/version`)).json()).webSocketDebuggerUrl);
 const target=await(await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent('about:blank')}`,{method:'PUT'})).json(),page=await cdp(target.webSocketDebuggerUrl);
 await page.send('Emulation.setDeviceMetricsOverride',{width:900,height:600,deviceScaleFactor:1,mobile:false});
 async function evaluate(expression){const r=await page.send('Runtime.evaluate',{expression,awaitPromise:true,returnByValue:true});if(r.exceptionDetails)throw Error(r.exceptionDetails.exception?.description||r.exceptionDetails.text);return r.result.value}
 await waitFor(()=>evaluate('!!document.body'));
 await evaluate("document.body.innerHTML='<h3>合成物流号避让测试</h3><div id=probe style=\"width:850px;height:500px\"></div>';void 0");
 await evaluate(`(0,eval)(${JSON.stringify(await readFile('node_modules/@antv/x6/dist/x6.min.js','utf8'))});void 0`);
 const source=await readFile('src/cljs/aspen_to_pid/frontend/auto-labels.js','utf8');
 const result=await evaluate(`(async()=>{const m={exports:{}};new Function('module','exports',${JSON.stringify(source)})(m,m.exports);const labels=m.exports,el=document.getElementById('probe');
 const g=new window.X6.Graph({container:el,width:850,height:500,grid:true,background:{color:'#fff'}});
 g.addNode({id:'obstacle',x:330,y:220,width:80,height:24,attrs:{body:{fill:'#eef',stroke:'#222'},label:{text:'设备'}}});
 const e=g.addEdge({id:'stream:test',source:{x:100,y:250},target:{x:600,y:250},vertices:[{x:200,y:250}],data:{entityKind:'stream'},labels:[
  {position:{distance:0.2,offset:50},attrs:{label:{text:'合成物流'}}},
  {position:{distance:0.5,offset:0,options:{keepGradient:true,ensureLegibility:true}},markup:[{tagName:'line',selector:'leader'},{tagName:'rect',selector:'body'},{tagName:'text',selector:'label'}],attrs:{rect:{ref:null,refWidth:null,refHeight:null},leader:{x1:0,y1:0,x2:0,y2:-8,stroke:'#38556b'},body:{x:-17,y:-25,width:34,height:17,fill:'#fff',stroke:'#38556b'},label:{x:0,y:-16.5,text:'101',fontSize:11,textAnchor:'middle',textVerticalAnchor:'middle'}}}
 ]});
 for(let i=0;i<100&&!el.querySelector('.x6-edge-label[data-index=\"1\"] rect');i++)await new Promise(r=>setTimeout(r,100));const v=el.querySelector('.x6-graph-svg-viewport'),node=g.getCellById('obstacle').getBBox(),box=()=>labels.toBox(el.querySelector('.x6-edge-label[data-index="1"] rect'),v),overlap=(a,b)=>a.x<b.x+b.width&&a.x+a.w>b.x&&a.y<b.y+b.height&&a.y+a.h>b.y;
 const before={box:box(),position:e.getLabels()[1].position,side:e.getLabels()[1].attrs.body.y,manual:e.getLabels()[0].position,source:e.getSource(),target:e.getTarget(),vertices:e.getVertices()};
 labels.autoPlace(g,el,{'stream:test':{distance:0.2,offset:50}});await new Promise(r=>setTimeout(r,500));
 const after={box:box(),position:e.getLabels()[1].position,side:e.getLabels()[1].attrs.body.y,manual:e.getLabels()[0].position,source:e.getSource(),target:e.getTarget(),vertices:e.getVertices(),leader:!!el.querySelector('.x6-edge-label[data-index="1"] line')};
 labels.autoPlace(g,el,{'stream:test':{distance:0.2,offset:50}});await new Promise(r=>setTimeout(r,300));return {before,after,second:e.getLabels()[1].position,secondSide:e.getLabels()[1].attrs.body.y,beforeOverlap:overlap(before.box,node),afterOverlap:overlap(after.box,node)}})()`);
 assert.equal(result.beforeOverlap,true);assert.equal(result.afterOverlap,false);assert.ok(result.before.position.distance!==result.after.position.distance || result.before.side!==result.after.side,'编号未避让');
 for(const key of ['manual','source','target','vertices'])assert.deepEqual(result.after[key],result.before[key],`${key} changed`);
 assert.deepEqual(result.second,result.after.position);assert.equal(result.secondSide,result.after.side);assert.equal(result.after.leader,true);
 const screenshot=await page.send('Page.captureScreenshot',{format:'png'});await writeFile('/tmp/aspen-number-badge.png',Buffer.from(screenshot.data,'base64'));
 console.log(JSON.stringify({status:'PASS',before:result.before.position.distance,after:result.after.position.distance,endpointAndManualRouteUnchanged:true,manualLabelUnchanged:true,leaderPreserved:true,screenshot:'/tmp/aspen-number-badge.png'}));
}finally{if(browser&&child){const exited=new Promise(r=>child.once('exit',r));browser.send('Browser.close').catch(()=>{});await Promise.race([exited,sleep(5000)]);if(child.exitCode===null)child.kill()}await rm(dir,{recursive:true,force:true})}
