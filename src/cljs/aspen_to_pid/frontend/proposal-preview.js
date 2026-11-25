/* Proposal overlay only: it never changes the graph model or persisted drawing. */
function affected(plan,model,routes,pid,positions={},dimensions={}){
 if(!plan||!model)return {streams:[],candidates:0,manualRoutes:0,overlaps:[]};
 const selected=plan.kind==='bulk-unit'?new Set(plan.ids||[]):null;
 const streams=selected ? model.streams.filter(s=>selected.has(s.from?.unit_id)||selected.has(s.to?.unit_id))
   : plan.kind==='unit' ? model.streams.filter(s=>s.from?.unit_id===plan.id||s.to?.unit_id===plan.id)
   : plan.kind==='stream'?model.streams.filter(s=>s.id===plan.id)
   : plan.kind==='junction'?model.streams.filter(s=>s.from?.junction_id===plan.id||s.to?.junction_id===plan.id):[];
 const ids=new Set(streams.map(s=>s.id));
 const overlaps=[];
 if(plan.operation==='move' && plan.after){
   const own=dimensions[`unit:${plan.id}`];
   if(own)for(const unit of model.units){
     if(unit.id===plan.id)continue;
     const p=positions[`unit:${unit.id}`],d=dimensions[`unit:${unit.id}`];
     if(p&&d&&plan.after.x<p.x+d.width&&plan.after.x+own.width>p.x&&plan.after.y<p.y+d.height&&plan.after.y+own.height>p.y)
       overlaps.push({id:unit.id,name:unit.name,tag:unit.tag||null});
   }
 }
 if(plan.operation==='arrange' && selected){
   const seen=new Set();
   for(const id of selected){const a=plan.after?.[`unit:${id}`],ad=dimensions[`unit:${id}`];if(!a||!ad)continue;
     for(const unit of model.units){if(unit.id===id)continue;
       const b=plan.after?.[`unit:${unit.id}`]||positions[`unit:${unit.id}`],bd=dimensions[`unit:${unit.id}`];
       if(b&&bd&&a.x<b.x+bd.width&&a.x+ad.width>b.x&&a.y<b.y+bd.height&&a.y+ad.height>b.y&&!seen.has(unit.id)){
         seen.add(unit.id);overlaps.push({id:unit.id,name:unit.name,tag:unit.tag||null});
       }
     }
   }
 }
 // Boundary connectors are drawing objects too; a moved device can cover them
 // even when it does not overlap another device.
 if((plan.operation==='move'&&plan.kind==='unit')||(plan.operation==='arrange'&&selected)){
   const targets=selected?[...selected]:[plan.id],seen=new Set();
   for(const id of targets){const a=selected?plan.after?.[`unit:${id}`]:plan.after,ad=dimensions[`unit:${id}`];if(!a||!ad)continue;
     for(const stream of model.streams){
       const side=stream.from==null?'in':stream.to==null?'out':null;if(!side)continue;
       const key=`boundary:${side}:${stream.id}`,b=positions[key],bd=dimensions[key];
       if(b&&bd&&a.x<b.x+bd.width&&a.x+ad.width>b.x&&a.y<b.y+bd.height&&a.y+ad.height>b.y&&!seen.has(key)){
         seen.add(key);overlaps.push({id:key,name:`图外${side==='in'?'输入':'输出'} · ${stream.tag||stream.name||stream.id}`});
       }
     }
   }
 }
 return {streams:streams.map(s=>({id:s.id,name:s.name,tag:s.tag||null})),overlaps,
   manualRoutes:streams.filter(s=>Object.prototype.hasOwnProperty.call(routes||{},`stream:${s.id}`)).length,
   candidates:(pid?.items||[]).filter(i=>ids.has(i.stream_id)).length};
}
function clear(container){
 container.querySelectorAll('.proposal-affected').forEach(e=>e.classList.remove('proposal-affected'));
 container.querySelectorAll('.proposal-ghost').forEach(e=>e.remove());
}
// Keep a new proposal visible after opening the side panel or moving a target
// off screen. This only changes the viewport; it never moves a drawing object.
const focusRequests=new WeakMap();
function focusWhenOutside(graph,container,plan){
 if(!plan){focusRequests.delete(graph);return;}
 const key=JSON.stringify(plan),previous=focusRequests.get(graph);
 if(previous?.key===key)return;
 const request={key};focusRequests.set(graph,request);
 requestAnimationFrame(()=>requestAnimationFrame(()=>{
   if(focusRequests.get(graph)!==request || !container.isConnected)return;
   let elements=[...container.querySelectorAll('.proposal-ghost')];
   if(!elements.length)elements=[...container.querySelectorAll('.proposal-affected')];
   const boxes=elements.map(e=>e.getBoundingClientRect()).filter(r=>r.width>0||r.height>0);
   if(!boxes.length)return;
   const area=container.getBoundingClientRect();
   const left=Math.min(...boxes.map(r=>r.left)),top=Math.min(...boxes.map(r=>r.top));
   const right=Math.max(...boxes.map(r=>r.right)),bottom=Math.max(...boxes.map(r=>r.bottom));
   if(left>=area.left+8 && top>=area.top+8 && right<=area.right-8 && bottom<=area.bottom-8)return;
   const a=graph.clientToLocal(left,top),b=graph.clientToLocal(right,bottom),zoom=graph.zoom();
   if(![a.x,a.y,b.x,b.y,zoom].every(Number.isFinite)||zoom<=0)return;
   graph.zoomToRect({x:a.x,y:a.y,width:Math.max(1,b.x-a.x),height:Math.max(1,b.y-a.y)},
                    {padding:32,maxScale:Math.max(zoom,1)});
 }));
}
function show(graph,container,plan,model,routes,pid,xScale=1){
 clear(container); focusWhenOutside(graph,container,plan); if(!plan)return;
 const impact=affected(plan,model,routes,pid), ids=new Set(impact.streams.map(s=>`stream:${s.id}`));
 if(plan.kind==='unit')ids.add(`unit:${plan.id}`);
 if(plan.kind==='junction')ids.add(`junction:${plan.id}`);
 if(plan.kind==='bulk-unit')for(const id of plan.ids||[])ids.add(`unit:${id}`);
 if(plan.kind==='annotation')ids.add(`annotation:${plan.id}`);
 if(plan.operation==='move-boundary' && ['in','out'].includes(plan.side))ids.add(`boundary:${plan.side}:${plan.id}`);
 if(plan.relative?.reference_id)ids.add(`unit:${plan.relative.reference_id}`);
 for(const e of container.querySelectorAll('.x6-cell')){
   const id=e.getAttribute('data-cell-id');
   if(ids.has(id)||impact.streams.some(s=>id===`pid-stream:${s.id}:a`||id===`pid-stream:${s.id}:b`))e.classList.add('proposal-affected');
 }
 if(plan.operation==='arrange' && plan.kind==='bulk-unit'){
   const viewport=container.querySelector('.x6-graph-svg-viewport');if(!viewport)return;
   const ns='http://www.w3.org/2000/svg',group=document.createElementNS(ns,'g');group.classList.add('proposal-ghost');group.setAttribute('pointer-events','none');
   for(const id of plan.ids||[]){const node=graph.getCellById(`unit:${id}`),target=plan.after?.[`unit:${id}`];if(!node||!target)continue;
     const b=node.getBBox(),rect=document.createElementNS(ns,'rect'),label=document.createElementNS(ns,'text');
     rect.setAttribute('x',target.x*xScale);rect.setAttribute('y',target.y);rect.setAttribute('width',b.width);rect.setAttribute('height',b.height);
     rect.setAttribute('fill','#5a9ed3');rect.setAttribute('fill-opacity','0.1');rect.setAttribute('stroke','#1971ad');rect.setAttribute('stroke-width','3');rect.setAttribute('stroke-dasharray','10 6');
     label.setAttribute('x',target.x*xScale+b.width/2);label.setAttribute('y',target.y-8);label.setAttribute('text-anchor','middle');label.setAttribute('fill','#135b91');label.setAttribute('font-size','14');label.textContent=id;
     group.append(rect,label);
   }viewport.append(group);return;
 }
 if(plan.operation==='route-vertices' && plan.kind==='stream' && Array.isArray(plan.after)){
   const viewport=container.querySelector('.x6-graph-svg-viewport');if(!viewport)return;
   const ns='http://www.w3.org/2000/svg',group=document.createElementNS(ns,'g');group.classList.add('proposal-ghost');group.setAttribute('pointer-events','none');
   plan.after.forEach((p,i)=>{const circle=document.createElementNS(ns,'circle'),text=document.createElementNS(ns,'text');
     circle.setAttribute('cx',p.x*xScale);circle.setAttribute('cy',p.y);circle.setAttribute('r','8');circle.setAttribute('fill','#fff');circle.setAttribute('stroke','#1971ad');circle.setAttribute('stroke-width','3');
     text.setAttribute('x',p.x*xScale+11);text.setAttribute('y',p.y-9);text.setAttribute('font-size','14');text.setAttribute('fill','#135b91');text.textContent=`折点 ${i+1}`;group.append(circle,text);
   });viewport.append(group);return;
 }
 if(plan.operation==='move-text' && plan.kind==='annotation' && plan.after){
   const node=graph.getCellById(`annotation:${plan.id}`),viewport=container.querySelector('.x6-graph-svg-viewport');
   if(!node||!viewport)return;
   const box=node.getBBox(),ns='http://www.w3.org/2000/svg',group=document.createElementNS(ns,'g'),rect=document.createElementNS(ns,'rect'),label=document.createElementNS(ns,'text');
   group.classList.add('proposal-ghost');group.setAttribute('pointer-events','none');
   rect.setAttribute('x',plan.after.x);rect.setAttribute('y',plan.after.y);rect.setAttribute('width',box.width);rect.setAttribute('height',box.height);
   rect.setAttribute('fill','#5a9ed3');rect.setAttribute('fill-opacity','0.1');rect.setAttribute('stroke','#1971ad');rect.setAttribute('stroke-dasharray','8 4');
   label.setAttribute('x',plan.after.x+4);label.setAttribute('y',plan.after.y+17);label.setAttribute('font-size','14');label.setAttribute('fill','#135b91');label.textContent=plan.before.text;
   group.append(rect,label);viewport.append(group);return;
 }
 if(['move-annotation','draw'].includes(plan.operation) && plan.kind==='annotation' && Array.isArray(plan.after)){
   const viewport=container.querySelector('.x6-graph-svg-viewport');if(!viewport)return;
   const ns='http://www.w3.org/2000/svg',group=document.createElementNS(ns,'g'),line=document.createElementNS(ns,'polyline');
   group.classList.add('proposal-ghost');group.setAttribute('pointer-events','none');
   line.setAttribute('points',plan.after.map(p=>`${p.x},${p.y}`).join(' '));line.setAttribute('fill','none');
   line.setAttribute('stroke','#1971ad');line.setAttribute('stroke-width','3');line.setAttribute('stroke-dasharray','10 6');
   group.append(line);viewport.append(group);return;
 }
 if(!plan.after||!((plan.operation==='move'&&plan.kind==='unit')||(plan.operation==='move-boundary'&&plan.kind==='stream'&&['in','out'].includes(plan.side))||(plan.operation==='move-junction'&&plan.kind==='junction')))return;
 const nodeId=plan.operation==='move-boundary'?`boundary:${plan.side}:${plan.id}`:plan.operation==='move-junction'?`junction:${plan.id}`:`unit:${plan.id}`;
 const node=graph.getCellById(nodeId), viewport=container.querySelector('.x6-graph-svg-viewport');
 if(!node||!viewport)return;
 const b=node.getBBox(), ns='http://www.w3.org/2000/svg', group=document.createElementNS(ns,'g');
 group.classList.add('proposal-ghost');group.setAttribute('pointer-events','none');
 const targetX=plan.after.x*xScale;
 const rect=document.createElementNS(ns,'rect');rect.setAttribute('x',targetX);rect.setAttribute('y',plan.after.y);
 rect.setAttribute('width',b.width);rect.setAttribute('height',b.height);rect.setAttribute('rx','4');
 rect.setAttribute('fill','#5a9ed3');rect.setAttribute('fill-opacity','0.10');rect.setAttribute('stroke','#1971ad');rect.setAttribute('stroke-width','3');rect.setAttribute('stroke-dasharray','10 6');
 const line=document.createElementNS(ns,'line');line.setAttribute('x1',b.x+b.width/2);line.setAttribute('y1',b.y+b.height/2);
 line.setAttribute('x2',targetX+b.width/2);line.setAttribute('y2',plan.after.y+b.height/2);
 line.setAttribute('stroke','#1971ad');line.setAttribute('stroke-width','2');line.setAttribute('stroke-dasharray','6 6');
 const text=document.createElementNS(ns,'text');text.setAttribute('x',targetX+b.width/2);text.setAttribute('y',plan.after.y-10);
 text.setAttribute('text-anchor','middle');text.setAttribute('fill','#135b91');text.setAttribute('font-size','16');text.textContent='目标位置（预览）';
 group.append(line,rect,text);viewport.append(group);
}
module.exports={affected,show,clear};
