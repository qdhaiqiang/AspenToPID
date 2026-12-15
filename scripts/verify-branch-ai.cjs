// Run after verify-edit-runs.cjs on disposable databases. Pi is opt-in.
const fs=require('node:fs'),path=require('node:path'),assert=require('node:assert/strict');
const puppeteer=require('puppeteer');
const source=process.env.EDIT_TEST_URL,root=process.env.BRANCH_TEST_URL||source;
const mode=process.env.EDIT_TEST_MODE||'local';
for(const host of [source,root])assert.match(host||'',/^http:\/\/127\.0\.0\.1:\d+$/);
assert.ok(['pi','local'].includes(mode));
const pause=ms=>new Promise(resolve=>setTimeout(resolve,ms));
async function api(url,body){
  const response=await fetch(url,body?{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)}:{});
  const result=await response.json();
  assert.ok(response.ok,result.error?.message||String(response.status));
  return result;
}

async function fixture(){
  const file=path.join(process.env.EDIT_TEST_OUTPUT||'artifacts/edit-regression','pid-manifest.json');
  const {drawing_id,version}=JSON.parse(fs.readFileSync(file,'utf8')).context;
  const {snapshot}=await api(source+'/api/assets/drawing/'+drawing_id+'/versions/'+version);
  const book=snapshot.drawing_book,[pfd,pid]=book.sheets;
  assert.deepEqual(book.sheets.map(x=>x.kind),['pfd','pid']);
  const independent={...structuredClone(pfd),id:'separate',title:'独立模型'};
  book.sheets.push(independent);
  book.active_id=pfd.id;
  for(const page of book.sheets){
    const s=page.snapshot;
    s.pid.source_version=1;
    s.edit_journal=[];
    if(page===independent)continue;
    const model=s.case,feed=model.streams.find(x=>x.id==='feed'),target=feed.to;
    assert.equal(target.unit_id,'feed-pump-01');
    model.schema_version='0.3.0';
    model.junctions=[{id:'junction-a',name:'合成支路',source:{origin:'unknown',source_reference:null},
      ports:['in','out-a','out-b'].map(id=>({id,direction:id==='in'?'in':'out'}))}];
    feed.to={junction_id:'junction-a',port_id:'in'};
    feed.field_provenance.to={origin:'manual',source_reference:'合成显式重连',
      original_json:JSON.stringify(target),original_origin:'unknown'};
    const manual={origin:'manual',source_reference:'合成输入'};
    for(const id of ['branch-a','branch-b']){
      const main=id==='branch-a';
      model.streams.push({id,name:'合成 '+id,from:{junction_id:'junction-a',port_id:main?'out-a':'out-b'},to:main?target:null,
        temperature_k:null,pressure_pa_abs:null,mass_flow_kg_h:main?feed.mass_flow_kg_h:null,mass_fractions:main?feed.mass_fractions:null,
        field_provenance:{name:manual,from:manual,to:manual,...(main?{mass_flow_kg_h:manual,mass_fractions:manual}:{})}});
    }
    s.pid.pump_stations.find(x=>x.inlet==='feed').inlet='branch-a';
    s.positions['junction:junction-a']={x:209,y:827};
  }
  Object.assign(snapshot,pfd.snapshot);
  const empty=structuredClone(snapshot);
  for(const page of [empty,...empty.drawing_book.sheets.map(x=>x.snapshot)])page.pid=null;
  const {id}=await api(root+'/api/assets/drawing?branch_model=1',{name:'合成三页支路改图回归',snapshot:empty,
    shared_assignments:{[pfd.id]:'common',[pid.id]:'common',separate:'other'}});
  await api(root+'/api/drawings/'+id+'/experimental-branch-geometry',
    {expected_version:1,message:'合成回归',editor:'test',snapshot});
  return {id,book};
}

async function check(browser,index){
  const {id,book}=await fixture();
  const ctx=await browser.createBrowserContext();
  const p=await ctx.newPage();
  try{
    const errors=[];
    p.on('pageerror',e=>errors.push(String(e)));
    await p.setViewport({width:1820,height:1110});
    await p.goto(root,{waitUntil:'domcontentloaded'});
    await p.waitForFunction(()=>document.querySelector('select[aria-label=切换历史会话]:enabled'));
    await p.waitForFunction(id=>Array.from(document.querySelectorAll('select[aria-label=切换历史会话] option')).some(x=>x.value===id),{},id);
    await pause(3000);
    assert.deepEqual(await p.select('select[aria-label=切换历史会话]',id),[id]);
    await p.waitForFunction(sheet=>document.querySelector('select[aria-label=当前图页]:enabled')?.value===sheet &&
      document.body.innerText.includes('图纸 V2'),{timeout:45000},book.sheets[0].id);
    if(index)await p.select('select[aria-label=当前图页]',book.sheets[index].id);
    await pause(index?9500:4600);
    assert.equal(await p.$('select[aria-label=改图方式],select[aria-label=参考资料解读方式],input[aria-label="Pi 申请码"]'),null);
    assert.equal(await p.$$eval('.session-chat textarea',els=>els.filter(e=>e.offsetWidth).length),1);
    assert.doesNotMatch(await p.$eval('.session-chat',el=>el.innerText),/\bPi\b|Kimi|改图方式|浏览器授权|本地规则/);
    const access=(await (await fetch(root+'/api/health')).json()).features;
    const auto=access.ai_edit_online && ['manager','member'].includes(access.ai_edit_access)?'pi':'local';
    assert.equal(auto,mode,'测试期望与当前服务的自动处理方式不一致，未提交指令');
    const text=index?'在 branch-b 上加一个温度指示 TI':'将设备 E-104 名称改为甲醇冷却器，同时在 branch-b 上加一个截止阀，连接点 junction-a 向右移动 20';
    await p.focus('#proposal-command');
    await p.keyboard.sendCharacter(text);
    const proposed=p.waitForResponse(r=>r.url().endsWith(index?'/layout':'/pages') && r.request().method()==='POST',{timeout:90000});
    await p.keyboard.press('Enter');
    const response=await proposed,plan=await response.json();
    assert.equal(plan.mode,mode);
    assert.equal(plan.state,'ready',plan.message);
    if(mode==='pi')assert.ok(plan.trace.includes('preview_changes'));
    assert.equal(plan.scope.pages.length,index?1:2);
    if(index){
      const geometry=JSON.parse(response.request().postData()).geometry;
      Object.assign(geometry.canvas,{intended_width_mm:752,intended_height_mm:465});
      const result=await api(root+'/api/pfd/layout-review',geometry);
      assert.equal(result.metrics.crossings,0);
      assert.deepEqual(result.findings,[]);
    }
    await p.waitForSelector('.action-review button.primary');
    assert.equal(await p.$$eval('.action-preview',ns=>ns.length),index?2:4);
    const click=async text=>p.evaluate(text=>{
      const b=Array.from(document.querySelectorAll('button')).find(x=>x.offsetWidth&&!x.disabled&&x.innerText.trim()===text);
      if(!b)throw Error(text);
      b.click();
    },text);
    await click('确认应用到草稿');
    await p.waitForFunction(()=>document.querySelector('.session-chat')?.innerText.includes('逐项预览的修改已应用到草稿'));
    await click('保存图纸版本');
    await p.waitForFunction(()=>document.querySelector('.session-chat')?.innerText.includes('已保存图纸 V3'));
    const saved=await api(root+'/api/assets/drawing/'+id+'/versions/3?branch_model=1');
    const pages=saved.snapshot.drawing_book.sheets.map(s=>s.snapshot),old=book.sheets.map(s=>s.snapshot);
    const item=pages[index].pid.items.at(-1);
    assert.equal(item.kind,index?'instrument':'valve');
    assert.equal(item.stream_id,'branch-b');
    if(index)assert.equal(item.symbol_code,'TI');
    assert.deepEqual(pages[index].pid.items.slice(0,-1),old[index].pid.items);
    assert.deepEqual(pages[index].pid.signals,old[index].pid.signals);
    assert.deepEqual(pages[1-index].pid,old[1-index].pid);
    assert.deepEqual(pages[2],old[2]);
    for(const i of [0,1]){
      assert.deepEqual(pages[i].case.streams,old[i].case.streams);
      assert.deepEqual(pages[i].case.junctions,old[i].case.junctions);
      assert.equal(pages[i].positions['junction:junction-a'].x,!index&&!i?229:209);
      const name=s=>s.case.units.find(x=>x.tag==='E-104').name;
      assert.equal(name(pages[i]),index?name(old[i]):'甲醇冷却器');
    }
    assert.deepEqual(errors,[]);
    console.log('PASS shared branch',mode,book.sheets[index].kind,'V3');
  }finally{await ctx.close()}
}
(async()=>{
  const browser=await puppeteer.launch({executablePath:process.env.CHROMIUM});
  try{for(const i of [0,1])await check(browser,i)}finally{await browser.close()}
})().catch(e=>{console.error(e.message.slice(0,450),e.stack.split('\n').filter(s=>s.includes('verify-branch-ai.cjs')).slice(-3));process.exitCode=1});
