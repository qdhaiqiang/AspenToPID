// Run against an isolated shadow-cljs dev server and disposable SQLite database only.
// Uses puppeteer from NODE_PATH. Model traffic is disabled unless explicitly selected.
const assert=require('node:assert/strict'),fs=require('node:fs'),path=require('node:path');
const puppeteer=require('puppeteer');
const root=process.env.EDIT_TEST_URL,mode=process.env.EDIT_TEST_MODE||'local';
assert.match(root||'',/^http:\/\/127\.0\.0\.1:\d+$/);
assert.ok(['pi','local'].includes(mode));
const out=path.resolve(process.env.EDIT_TEST_OUTPUT||'artifacts/edit-regression');
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
fs.mkdirSync(out,{recursive:true});
(async()=>{
 const browser=await puppeteer.launch({executablePath:process.env.CHROMIUM});
 const p=await browser.newPage();
 try{
  const errors=[];
  p.on('pageerror',e=>errors.push(String(e)));
  await p.setViewport({width:1820,height:1110});
  await p.goto(root,{waitUntil:'domcontentloaded'});
  await p.waitForFunction(()=>document.querySelector('select option')&&window.aspen_to_pid?.frontend?.remote);
  const click=async text=>{
    await p.waitForFunction(t=>Array.from(document.querySelectorAll('button,summary')).some(el=>el.offsetWidth&&!el.disabled&&el.innerText.trim().includes(t)),{},text);
    await p.evaluate(t=>Array.from(document.querySelectorAll('button,summary')).find(el=>el.offsetWidth&&!el.disabled&&el.innerText.trim().includes(t)).click(),text);
    await sleep(350);
  };
  const cmd=async text=>{await p.focus('#proposal-command');await p.keyboard.sendCharacter(text);await p.keyboard.press('Enter');await sleep(400)};
  const ready=async selector=>p.waitForSelector(selector,{visible:true,timeout:75000});
  const state=()=>p.evaluate(()=>{
    const db=cljs.core.deref(re_frame.db.app_db), f=aspen_to_pid.frontend;
    const read=k=>cljs.core.clj__GT_js(cljs.core.get(db,cljs.core.keyword(k)));
    const plan=read('edit-actions');
    return {rows:plan?.rows,q:plan?.questions,undo:read('undo-stack')?.length,mode:plan?.mode,
      context:cljs.core.clj__GT_js(aspen_to_pid.dxf_import_state.context(db)),
      snap:cljs.core.clj__GT_js(f.remote.drawing_snapshot(db))};
  });
  const version=async v=>p.waitForFunction(n=>{
    const c=aspen_to_pid.dxf_import_state.context(cljs.core.deref(re_frame.db.app_db));
    return cljs.core.clj__GT_js(c)?.version===n;
  },{timeout:30000},v);
  const source=await p.evaluate(()=>{const opt=[...document.querySelectorAll('option')].find(o=>o.textContent.includes('30%'));opt.closest('select').id='material';return opt.value});
  await p.select('#material',source);await p.type('textarea','甲醇水精馏改图回归 '+Date.now());await click('创建会话');
  await ready('#proposal-command');await version(1);await sleep(3000);
  const base=await state();assert.equal(base.snap.pid.items.length,40);
  assert.equal(await p.$('select[aria-label=改图方式],select[aria-label=参考资料解读方式],input[aria-label="Pi 申请码"]'),null);
  assert.equal(await p.$$eval('.session-chat textarea',els=>els.filter(e=>e.offsetWidth).length),1);
  assert.doesNotMatch(await p.$eval('.session-chat',el=>el.innerText),/\bPi\b|Kimi|改图方式|浏览器授权|本地规则/);
  const access=(await (await fetch(root+'/api/health')).json()).features;
  const auto=access.ai_edit_online && ['manager','member'].includes(access.ai_edit_access)?'pi':'local';
  assert.equal(auto,mode,'测试期望与当前服务的自动处理方式不一致，未提交指令');
  await cmd('E-104 上增加仪表');await ready('.action-question');
  const first=await state();assert.equal(first.mode,mode);assert.match(first.q[0].prompt,/E-104.*S-112.*TIC-204/);
  assert.deepEqual(first.snap,base.snap);assert.equal(await p.$('.action-review button.primary'),null);
  await cmd('出口另加一个 TI，保留原控制回路');await ready('.action-review button.primary');
  let preview=await state();assert.deepEqual(preview.rows.map(x=>x.op),['instrument','bind']);
  assert.equal(preview.rows[1].stream,'distillate-cooled');assert.deepEqual(preview.snap,base.snap);
  await click('查看局部试排图');await sleep(500);await p.screenshot({path:path.join(out,'preview.png')});
  await click('确认应用到草稿');await sleep(2600);
  const added=await state();assert.equal(added.undo,base.undo+1);
  const ti=added.snap.pid.items.at(-1);
  assert.equal(ti.symbol_code,'TI');assert.equal(ti.stream_id,'distillate-cooled');assert.ok(ti.pfd_anchor);
  assert.deepEqual(added.snap.pid.items.slice(0,-1),base.snap.pid.items);assert.deepEqual(added.snap.pid.signals,base.snap.pid.signals);
  await click('保存图纸版本');await version(2);await sleep(1800);
  const proof=await (await fetch(root+'/api/drawings/'+base.context.drawing_id+'/versions/2/basis')).json();
  const receipt=proof.evidence.ai_edit_receipts?.[0];
  assert.equal(receipt?.fields.pid,'matches_preview');assert.equal(receipt.mode,mode);
  assert.deepEqual(receipt.ops,['instrument','bind']);
  fs.writeFileSync(path.join(out,'receipt.json'),JSON.stringify(receipt,null,2));
  await click('新建图页');await click('新建 P&ID 图页');await sleep(4500);
  await click('保存图纸版本');await version(3);await sleep(1700);
  const saved=await state();
  await p.reload({waitUntil:'domcontentloaded'});
  await p.waitForFunction(id=>[...document.querySelectorAll('select[aria-label=切换历史会话] option')].some(o=>o.value===id),{},saved.context.drawing_id);
  await p.select('select[aria-label=切换历史会话]',saved.context.drawing_id);await version(3);await sleep(2500);
  const ids=saved.snap.drawing_book.sheets.map(s=>s.id);
  // Reopening a P&ID must mount it without first switching to a PFD and back.
  assert.equal(saved.snap.drawing_book.active_id,ids[1]);
  await p.waitForFunction(()=>document.querySelector('.pid-drawing .x6-node')?.getBoundingClientRect().width>0,{timeout:30000});
  for(const [i,kind] of ['pfd','pid'].entries()){
    await p.select('select[aria-label=当前图页]',ids[i]);await sleep(i?9500:3800);
    const report=await p.evaluate(kind=>{
      const f=aspen_to_pid.frontend,db=cljs.core.deref(re_frame.db.app_db);
      const graph=kind==='pid'?f.pid_canvas:f.canvas;
      const rendered=cljs.core.clj__GT_js(graph.capture_cad_routes(db));
      return {context:cljs.core.clj__GT_js(aspen_to_pid.dxf_import_state.context(db)),spec:graph.valve_layout(db),rendered};
    },kind);
    const {context,spec,rendered}=report;
    assert.equal(context.version,3);assert.equal(context.sheet_id,ids[i]);assert.equal(spec.kind,kind);
    const live=await state();
    assert.deepEqual(live.snap.pid.items.find(x=>x.id===ti.id)?.pfd_anchor,ti.pfd_anchor);
    assert.deepEqual(live.snap.pid.signals,base.snap.pid.signals);
    const bound=spec.nodes.find(x=>x.id.endsWith(':'+ti.id));assert.ok(bound);
    await p.evaluate(([kind,id])=>{
      const f=aspen_to_pid.frontend,box=cljs.core.deref(kind==='pfd'?f.canvas.cad_graph:f.pid_canvas.live_canvas);
      const graph=cljs.core.get(box,cljs.core.keyword('graph')),b=graph.getCellById(id).getBBox();
      graph.zoomTo(.93);graph.centerPoint(b.x+35,b.y+120);
    },[kind,bound.id]);
    await sleep(350);
    await p.screenshot({path:path.join(out,kind+'.png'),captureBeyondViewport:false,clip:{x:300,y:450,width:1030,height:610}});
    spec.canvas.intended_width_mm=752;spec.canvas.intended_height_mm=465;
    fs.writeFileSync(path.join(out,kind+'-manifest.json'),JSON.stringify(report));
    for(const endpoint of ['pfd/layout-review','dxf/export','dwg/export']){
      const res=await fetch(root+'/api/'+endpoint,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(endpoint.includes('review')?spec:{...context,rendered})});
      const data=await res.json();assert.equal(res.status,200,data.error?.message);
      console.log(kind,context.version,endpoint,data.status||data.entities||res.status);
      if(data.base64){
        const fmt=endpoint.split('/')[0],bytes=Buffer.from(data.base64,'base64');
        if(fmt==='dwg'){assert.match(bytes.subarray(0,6).toString(),/^AC10/);assert.ok(data.verified);}
        fs.writeFileSync(path.join(out,kind+'.'+fmt),bytes);delete data.base64;
      }
      fs.writeFileSync(path.join(out,kind+'-'+endpoint.split('/')[0]+'.json'),JSON.stringify(data));
    }
  }
  assert.deepEqual(errors,[]);console.log('PASS',mode,saved.context.drawing_id,ti.tag);
 }catch(e){
  console.error(await p.evaluate(()=>document.querySelector('.session-chat')?.innerText.slice(-300)));
  await p.screenshot({path:path.join(out,'failure.png')});throw e;
 }finally{await browser.close()}
})().catch(e=>{console.error(String(e).slice(0,420),e.stack?.split('\n').filter(x=>x.includes('.cjs')).slice(-3));process.exitCode=1});
