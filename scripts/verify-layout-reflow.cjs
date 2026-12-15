// Run after verify-edit-runs.cjs, against the same disposable dev database.
const assert = require('node:assert/strict'), fs = require('node:fs'), path = require('node:path');
const root = process.env.EDIT_TEST_URL;
assert.match(root||'', /^http:\/\/127\.0\.0\.1:\d+$/);
const out = process.env.EDIT_TEST_OUTPUT;
const {context} = JSON.parse(fs.readFileSync(path.join(out,'pfd-manifest.json')));
const pause = ms => new Promise(r=>setTimeout(r,ms));
async function api(route, data) {
  const res = await fetch(root+'/api/assets/drawing'+route, data && {
    method:'POST', headers:{'Content-Type':'application/json'}, body: JSON.stringify(data)});
  const body = await res.json();
  assert.ok(res.ok, JSON.stringify(body.error)); return body;
}
(async()=>{
  const {snapshot} = await api('/'+context.drawing_id+'/versions/3');
  const page = snapshot.drawing_book.sheets.find(s=>s.id===context.sheet_id);
  const old = page.snapshot;
  const level = s => s.pid.items.find(x=>x.id==='bottom-lic').equipment_anchor;
  const latest = structuredClone(level(old));
  assert.equal(latest.side,'right');
  Object.assign(level(old), {side:'left',dx:-130,dy:20});
  old.positions['unit:product-cooler-01'].x += 7;
  old.label_offsets['stream:distillate-cooled']={distance:0.6,offset:-65};
  old.pid.items.at(-1).pfd_anchor.offset += 7;
  old.routes['stream:distillate-cooled']=[{x:3150,y:492},{x:3220,y:492}];
  old.pid_routes={'stream:feed':[{x:240,y:843}]};
  old.annotations.push({id:'manual-text',kind:'text',position:{x:645,y:520},text:'保留此标注'});
  snapshot.drawing_book.active_id = page.id;
  const legacy = await api('',{name:'历史重排回归 '+Date.now(),snapshot:{...old,drawing_book:snapshot.drawing_book}});
  const id = legacy.id;
  const browser = await require('puppeteer').launch({executablePath:process.env.CHROMIUM, args:['--no-sandbox']});
  try {
    const p = await browser.newPage();
    p.on('pageerror',e=>console.error(e.message));
    await p.setViewport({width:1820,height:1110});
    await p.goto(root); await pause(1900);
    await p.select('select[aria-label=切换历史会话]',context.drawing_id);
    await p.waitForSelector('#proposal-command'); await pause(1800);
    await p.select('select[aria-label=当前图页]',page.id); await pause(1800);
    const dispatch = (name,...args) => p.evaluate(([name,args])=>
      re_frame.core.dispatch_sync(cljs.core.vec([cljs.core.keyword(name),...args])),[name,args]);
    const open = async v=>{
      await dispatch('remote/open-drawing',id,v);
      await p.waitForFunction(([id,v])=>{
        const db=cljs.core.deref(re_frame.db.app_db);
        const c=cljs.core.clj__GT_js(aspen_to_pid.dxf_import_state.context(db));
        return c?.drawing_id===id && c.version===v;
      },{timeout:25000},[id,v]); await pause(1900);
    };
    const state = async ()=>{
      await p.waitForFunction(()=>{
        const db=cljs.core.deref(re_frame.db.app_db);
        try{return aspen_to_pid.frontend.canvas.valve_layout(db)?.nodes?.some(n=>n.id==='pfd-control:bottom-lic');}
        catch{return false;}
      },{timeout:18000});
      return p.evaluate(()=>{
        const db=cljs.core.deref(re_frame.db.app_db),f=aspen_to_pid.frontend;
        return {snap:cljs.core.clj__GT_js(f.remote.drawing_snapshot(db)),
          x:f.canvas.valve_layout(db)?.nodes?.find(n=>n.id==='pfd-control:bottom-lic')?.bbox[0]};
      });
    };
    const click = async text=>{
      assert.ok(await p.evaluate(text=>{
        const b=[...document.querySelectorAll('button')].find(el=>el.offsetWidth && el.innerText.trim()===text);
        if(!b||b.disabled)return false;b.click();return true;
      },text),text); await pause(2100);
    };
    await open(1);
    const first=await state();
    assert.ok(first.x>0);
    await click('一键重新排版');
    const next=await state();
    const expected=structuredClone(first.snap);
    for(const s of [expected,expected.drawing_book.sheets.find(x=>x.id===page.id).snapshot]){
      Object.assign(level(s),latest); s.edit_journal=next.snap.edit_journal;
    }
    assert.deepEqual(next.snap,expected);
    assert.ok(next.x>first.x+200);
    assert.equal(next.snap.edit_journal.at(-1).event,':reset-layout');
    await dispatch('editor/undo'); await pause(900);
    assert.deepEqual(level((await state()).snap),level(first.snap));
    await dispatch('editor/redo'); await pause(1100);
    const redone=await state();
    assert.deepEqual(level(redone.snap),latest);
    await click('一键重新排版');
    assert.deepEqual((await state()).snap,redone.snap);
    const v2=await api('/'+id+'/versions',{expected_version:1,message:'保存重排结果',snapshot:redone.snap});
    assert.equal(v2.version,2);
    await open(2);
    const reopened=(await state()).snap;
    assert.deepEqual(level(reopened),latest);
    for(const key of ['routes','pid_routes','positions','label_offsets','annotations','pid'])
      assert.deepEqual(reopened[key],next.snap[key], key);
    await open(1);
    const history=await state();
    await click('一键重新排版');
    const preview=await state();
    assert.deepEqual(preview.snap,history.snap);
    assert.equal(preview.x,next.x);
    await click('退出重排预览');
    assert.deepEqual(await state(),history);
    assert.deepEqual((await api('/'+id+'/versions/1')).snapshot,legacy.snapshot);
    console.log('PASS legacy reflow, manual pins, undo/redo, save/reopen, read-only preview',id);
  } finally {await browser.close();}
})().catch(e=>{console.error(String(e).slice(0,360),e.stack?.split('\n').filter(l=>l.includes('.cjs')).slice(-2));process.exitCode=1});
