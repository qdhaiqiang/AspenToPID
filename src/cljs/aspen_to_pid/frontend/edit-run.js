const {sheetInfo}=require('./review-frame.js');
const {Graph,routerPresets}=require('@antv/x6');
const {layoutBranchPreview}=require('./branch-diagram.js');
const {layoutBranchPid}=require('./branch-pid-diagram.js');
const {layoutPid}=require('./pid_diagram.js');
const {layoutDiagram}=require('./diagram.js');
const {installAdaptiveFallback}=require('./adaptive-router.js');
const {renderAnnotations}=require('./drawing-tools.js');
const controls=require('./pfd-control-layer.js');
const inline=require('./pid-inline-controls.js');
const {placeBranchPidLabels}=require('./branch-pid-labels.js');
const {mountAutoPlace}=require('./auto-labels.js');
const {capture}=require('./pfd-review.js');
let owner;
const sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms));
const base='/api/ai/edit-runs';
async function request(url,body){
  // getRandomValues also works on the existing intranet HTTP workbench.
  owner??=crypto.randomUUID?.() ?? 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g,c=>{
    const n=crypto.getRandomValues(new Uint8Array(1))[0]&15;
    return (c==='x'?n:8|(n&3)).toString(16);
  });
  const r=await fetch(url,{method:body?'POST':'GET',headers:{'Content-Type':'application/json','X-Edit-Owner':owner},
    body:body?JSON.stringify(body):undefined,signal:AbortSignal.timeout(35000)});
  const result=await r.json();
  if(!r.ok)throw Error(result.error?.message||'服务异常，原稿未修改。');
  return result;
}
const jobs=new Map();
async function run(token,op,data){
  for(const [key,prev] of jobs)if(prev.expires<Date.now())jobs.delete(key);
  const job=jobs.get(token)||{};
  job.expires=Date.now()+15*60*1000;
  jobs.set(token,job);
  const update=(action,payload)=>request(base+'/'+job.id+'/'+action,{...payload,revision:job.revision,draft_digest:job.digest});
  if(op==='cancel'){job.stopped=true;jobs.delete(token);if(job.id)await update('cancel',{}).catch(()=>{});return;}
  if(op==='layout'){
    const proof=await trial(data.candidate,data.rows);
    job.book=data.candidate.drawing_book;
    if(job.stopped)return;
    data={geometry:proof.geometry,candidate:data.candidate};
    job.image=proof.image;
  }
  let result;
  try{
    result=op==='start'?await request(base,data):await update(op,data);
  }catch(e){
    // A lost response may follow a successful release. Repeat the identical receipt request only.
    if(op!=='apply'||job.stopped||!(e instanceof TypeError||e.name==='TimeoutError'))throw e;
    result=await update(op,data);
  }
  Object.assign(job,{id:result.run_id,digest:result.draft_digest,revision:result.revision});
  const deadline=Date.now()+70000;
  while(result.state==='planning'&&!job.stopped){
    if(Date.now()>deadline)throw Error('任务超时，草稿未改动。');
    await sleep(450);
    result=await request(base+'/'+job.id);
    job.revision=result.revision;
  }
  if(result.state==='awaiting_pages'&&!job.stopped){
    const pages=[];
    for(const peer of result.scope.peers){
      if(job.stopped)return;
      const old=job.book.sheets.find(s=>s.id===peer.id);
      if(!old||old.kind!==peer.kind)throw Error('共享图页已变化，请重新预览。');
      const measure=async page=>(await trial({...page.snapshot,drawing_book:{active_id:peer.id,sheets:[page]}},[])).geometry;
      pages.push({id:peer.id,before:await measure(old),after:await measure(peer)});
    }
    if(job.stopped)return;
    result=await update('pages',{pages});
    job.revision=result.revision;
  }
  delete job.book;
  if(job.stopped){await update('cancel',{}).catch(()=>{});return;}
  if(['timed_out','failed','stale'].includes(result.state)){jobs.delete(token);throw Error(result.message||'任务失效。');}
  if(result.state==='released'||result.state==='answered')jobs.delete(token);
  if(result.state==='ready')result.image=job.image;
  return result;
}
// Use the production renderers and an independent, measurable SVG. Never dispatch
// edits, pan the user's viewport, or add the thumbnail to the drawing model.
async function trial(s,rows){
  const pid=s.drawing_book?.sheets.find(x=>x.id===s.drawing_book.active_id)?.kind==='pid';
  const host=document.createElement('div');
  host.style.cssText='position:fixed;left:-10000px;top:0;width:1800px;height:1100px;opacity:0;pointer-events:none';
  document.body.append(host);
  const graph=new Graph({container:host,width:1800,height:1100,interacting:false});
  let controller,labels,relief,controlsReady=false,labelsReady=false;
  try{
    await document.fonts.ready;
    const branch=s.case.schema_version==='0.3.0';
    if(pid){
      const diagram=branch?await layoutBranchPid(s.case,s.symbols,s.mapping,s.positions,s.pid_routes||s.routes,
        s.label_offsets,s.pid,s.annotations,true):await layoutPid(s.case,s.symbols,s.mapping,s.positions,s.pid_routes||s.routes,s.pid,null,
        {avoidCandidateBoxes:true,usePortMidpoint:true,inlineAnchors:true,labelOffsets:s.label_offsets,annotations:s.annotations});
      graph.fromJSON(require('./port-exit-router.js').install(diagram,routerPresets.manhattan));
      relief=require('./pid-relief.js').install(graph);
      controller=inline.install(graph,s.pid.items);
      renderAnnotations(graph,s.annotations);
      graph.zoomToFit({padding:30,maxScale:1.5});
    }else{
      const junctions=Object.fromEntries(Object.entries(s.positions||{}).filter(([key])=>key.startsWith('junction:'))
        .map(([key,point])=>[key.slice(9),point]));
      const diagram=branch?await layoutBranchPreview(s.case,s.symbols,s.mapping,s.positions,s.routes,s.label_offsets,junctions):
        await layoutDiagram(s.case,s.symbols,s.mapping,s.positions,s.routes,s.label_offsets);
      controller=controls.install(graph,{onSettled:()=>{
        controlsReady=true;
        labelsReady=false;
        labels.schedule();
      }});
      labels=mountAutoPlace(graph,host,()=>s.label_offsets,(_,badges)=>{
        labelsReady=controlsReady && badges!==undefined;
      });
      graph.fromJSON(installAdaptiveFallback(diagram,routerPresets));
      renderAnnotations(graph,s.annotations);
      controller.sync(s.pid);
      // X6 routes first, then positions the inline objects, then places labels.
      // A fixed delay could capture the unplaced labels on a busy browser.
      const until=performance.now()+8000;
      while(!labelsReady && performance.now()<until)await sleep(50);
      if(!labelsReady)throw Error('设备与标注尚未完成排版，请稍后重试。');
    }
    if(pid){
      await sleep(450);
      // X6 can reroute signals as inline controls settle. Re-measure until
      // no labels moved on the last pass, with the same bound as the canvas.
      for(let attempt=0;attempt<=10;attempt++){
        const placed=placeBranchPidLabels(graph,host,s.label_offsets||{});
        if(placed.complete && (attempt===10 || (attempt>0 && !placed.changed)))break;
        if(attempt===10)throw Error(placed.reason||'标注排版尚未完成。');
        await sleep(200);
      }
    }
    await sleep(280);
    const geometry=capture(graph,host,{kind:pid?'pid':'pfd',
      frame:sheetInfo(s.drawing_book?.sheets?.find(x=>x.id===s.drawing_book.active_id),s.case,s.input_source)});
    const focus=rows.flatMap(r=>r.op==='bind'?(r.anchor?['unit:'+r.anchor.unit_id]:['stream:'+r.stream]):r.id?[(r.kind==='stream'||r.kind==='junction'?r.kind:'unit')+':'+r.id]:[]);
    for(const row of rows.filter(r=>r.op==='instrument')){
      const item=s.pid.items.find(x=>x.tag===row.tag);
      if(item)focus.push((pid?'pid:':'pfd-control:')+item.id);
    }
    const cells=focus.map(id=>graph.getCellById(id)).filter(Boolean);
    const bounds=cells.length?graph.getCellsBBox(cells):graph.getContentBBox();
    const viewport=host.querySelector('.x6-graph-svg-viewport').cloneNode(true);
    viewport.removeAttribute('transform');
    viewport.querySelectorAll('foreignObject,script,image,a').forEach(x=>x.remove());
    const svg=document.createElementNS('http://www.w3.org/2000/svg','svg');
    svg.setAttribute('viewBox',[bounds.x-135,bounds.y-260,bounds.width+270,bounds.height+520].join(' '));
    svg.appendChild(viewport);
    return {geometry,image:'data:image/svg+xml;charset=utf-8,'+encodeURIComponent(new XMLSerializer().serializeToString(svg))};
  }finally{controller?.dispose();labels?.dispose();relief?.();graph.dispose();host.remove();}
}
// After an edit X6 recreates the graph asynchronously. Never pan an old sheet.
let focusRequest=0;
function locate(getGraph,ids,failed){
  const request=++focusRequest,until=performance.now()+6000;
  let previous='',stable=0;
  function frame(){
    if(request!==focusRequest)return;
    const graph=getGraph();
    const nodes=ids.map(id=>graph?.getCellById('pfd-control:'+id)||graph?.getCellById('pid:'+id));
    if(nodes.every(n=>n?.isVisible()&&graph.findViewByCell(n))){
      const parents=nodes.map(n=>n.getData()?.equipmentAnchor?.unit_id)
        .filter(Boolean).map(id=>graph.getCellById('unit:'+id)).filter(Boolean);
      let bounds=graph.getCellsBBox([...nodes,...parents]);
      const rect=graph.container.getBoundingClientRect();
      const stage=graph.container.closest('.pfd-sheet-stage');
      if(stage)stage.scrollTop+=rect.top+rect.height/2-stage.getBoundingClientRect().top-stage.clientHeight/2;
      const key=[bounds.x,bounds.y,bounds.width,bounds.height,rect.width,rect.height,graph.zoom()].join(',');
      stable=previous===key?stable+1:0; previous=key;
      if(stable>=10&&rect.width&&rect.height){
        const height=stage?Math.min(stage.clientHeight,rect.height):rect.height;
        // On a short screen frame the measurement leads, not the full
        // height of a column or cooler. Include the actual process tap.
        if(nodes.length===1||height<bounds.height+88){
          const leads=ids.map(id=>graph.getCellById('pfd-lead:'+id));
          if(leads.every(Boolean))bounds=graph.getCellsBBox([...nodes,...leads]);
        }
        const zoom=Math.min(1.65,rect.width/(bounds.width+148),height/(bounds.height+88));
        graph.zoomTo(Math.max(.15,zoom));
        graph.centerPoint(bounds.x+bounds.width/2,bounds.y+bounds.height/2);
        // The sheet is taller than the visible workspace on small screens.
        if(stage){
          const area=stage.getBoundingClientRect(),paper=graph.container.getBoundingClientRect();
          stage.scrollTop+=paper.top+paper.height/2-area.top-area.height/2;
        }
        for(const el of graph.container.querySelectorAll('.instrument-found'))el.classList.remove('instrument-found');
        for(const node of nodes){
          const el=graph.findViewByCell(node).container;
          el.classList.add('instrument-found');
          setTimeout(()=>el.classList.remove('instrument-found'),4000);
        }
        return;
      }
    }
    if(performance.now()<until)requestAnimationFrame(frame);
    else failed();
  }
  requestAnimationFrame(frame);
}
module.exports={run,locate};
