/* Avoid visible label collisions without changing stream endpoints or saved manual labels. */
function intersects(a,b) { return a.x < b.x+b.w && a.x+a.w>b.x && a.y<b.y+b.h && a.y+a.h>b.y; }
function inside(p,r){return p.x>=r.x && p.x<=r.x+r.w && p.y>=r.y && p.y<=r.y+r.h;}
function segmentHits(a,b,r){
  if(inside(a,r)||inside(b,r))return true;
  let lo=0,hi=1; const dx=b.x-a.x,dy=b.y-a.y;
  for(const [p,q] of [[-dx,a.x-r.x],[dx,r.x+r.w-a.x],[-dy,a.y-r.y],[dy,r.y+r.h-a.y]]){
    if(Math.abs(p)<1e-9){if(q<0)return false;continue;} const t=q/p;
    if(p<0)lo=Math.max(lo,t);else hi=Math.min(hi,t);if(lo>hi)return false;
  } return true;
}
function pointDistance(point, a, b) {
  const dx=b.x-a.x,dy=b.y-a.y,len=dx*dx+dy*dy;
  const t=len ? Math.max(0,Math.min(1,((point.x-a.x)*dx+(point.y-a.y)*dy)/len)) : 0;
  return Math.hypot(point.x-a.x-t*dx,point.y-a.y-t*dy);
}
function lineDistance(point,line) {
  return Math.min(Infinity,...line.points.slice(1).map((p,i)=>pointDistance(point,line.points[i],p)));
}
function labelBox(point,w,h,padding=3){return {x:point.x-w/2-padding,y:point.y-h/2-padding,w:w+2*padding,h:h+2*padding};}
function pointAt(points, distance, offset){
  const lengths=[];let total=0;
  for(let i=1;i<points.length;i++){const len=Math.hypot(points[i].x-points[i-1].x,points[i].y-points[i-1].y);lengths.push(len);total+=len;}
  if(total<0.01)return null;
  let left=Math.max(0,Math.min(1,distance))*total;
  for(let i=0;i<lengths.length;i++){
    const len=lengths[i]; if(len<0.001)continue;
    if(left<=len || i===lengths.length-1){const a=points[i],b=points[i+1],t=Math.min(1,left/len),dx=(b.x-a.x)/len,dy=(b.y-a.y)/len;
      return {x:a.x+(b.x-a.x)*t-dy*offset,y:a.y+(b.y-a.y)*t+dx*offset};}
    left-=len;
  }return null;
}
// Compute the actual X6 label transform for each possible distance.
function transformBox(matrix,box) {
  if(!matrix || ![matrix.a,matrix.b,matrix.c,matrix.d,matrix.e,matrix.f,box.x,box.y,box.w,box.h].every(Number.isFinite))return null;
  const corners=[[box.x,box.y],[box.x+box.w,box.y],[box.x,box.y+box.h],[box.x+box.w,box.y+box.h]]
    .map(([x,y])=>({x:matrix.a*x+matrix.c*y+matrix.e,y:matrix.b*x+matrix.d*y+matrix.f}));
  const xs=corners.map(p=>p.x),ys=corners.map(p=>p.y);
  return {x:Math.min(...xs),y:Math.min(...ys),w:Math.max(...xs)-Math.min(...xs),h:Math.max(...ys)-Math.min(...ys)};
}
function badgeBox(matrix,width,height) {return transformBox(matrix,{x:-width/2,y:-8-height,w:width,h:height});}
function unionBoxes(a,b) {
  if(!b || !b.w || !b.h)return a;
  const x=Math.min(a.x,b.x),y=Math.min(a.y,b.y);
  return {x,y,w:Math.max(a.x+a.w,b.x+b.w)-x,h:Math.max(a.y+a.h,b.y+b.h)-y};
}
function chooseBadgePositions(spec){
  const occupied=[...spec.obstacles],result={};
  const segments=spec.lines.flatMap(e=>e.points.slice(1).map((p,i)=>[e.points[i],p]));
  const padding=Number.isFinite(spec.padding) && spec.padding>=0 ? spec.padding : 0;
  for(const edge of spec.edges){
    let best=null;
    const consider=candidate=>{
      const {distance,rect}=candidate;if(!rect)return;
      const clearance={x:rect.x-padding,y:rect.y-padding,w:rect.w+2*padding,h:rect.h+2*padding};
      const boxes=occupied.reduce((n,b)=>n+(intersects(clearance,b)?1:0),0);
      const lines=segments.reduce((n,[a,b])=>n+(segmentHits(a,b,rect)?1:0),0);
      const leaderHit=candidate.leader && occupied.some(box=>segmentHits(...candidate.leader,box));
      const score=boxes*100000+lines*10000+(leaderHit?1500:0)+(candidate.side && candidate.side!==edge.side?1:0)+Math.abs(distance-edge.distance)*100;
      if(!best||score<best.score)best={distance,rect,score,...(candidate.side?{side:candidate.side}:{}),
        ...(Number.isFinite(candidate.offset)?{offset:candidate.offset}:{})};
    };
    edge.candidates.forEach(consider);
    // A narrow clear gap may lie between the coarse samples; refine only on conflict.
    if(best && best.score>=10000 && typeof edge.refine==='function')edge.refine().forEach(consider);
    if(best){
      if(spec.keepOnConflict && best.score>=10000) {
        const current=edge.candidates.find(candidate=>candidate.distance===edge.distance &&
          (edge.offset===undefined || candidate.offset===edge.offset) && candidate.rect);
        if(current)best={distance:edge.distance,rect:current.rect,score:best.score,unresolved:true,
          ...(Number.isFinite(current.offset)?{offset:current.offset}:{})};
      }
      occupied.push(best.rect);result[edge.id]=best;
    }
  }
  return result;
}
function choosePositions(spec) {
  const occupied=[...spec.obstacles], result={};
  const padding=Number.isFinite(spec.padding) && spec.padding>=0 ? spec.padding : 3;
  const edges=spec.edges.filter(e=>e.points.length>=2 && e.width>0 && e.height>0);
  const lineSegments=(spec.lines || edges).flatMap(e=>e.points.slice(1).map((p,i)=>[e.points[i],p]));
  const order=[...edges.filter(e=>e.pinned),...edges.filter(e=>!e.pinned)];
  for(const edge of order){
    const current=edge.position || {distance:0.5,offset:0};
    const offsets=spec.offsets || [35,-35,65,-65,95,-95,130,-130,165,-165,200,-200];
    const options=edge.pinned?[current]:[current,...[0.5,0.3,0.7,0.2,0.8,0.1,0.4,0.6,0.9].flatMap(distance=>offsets.map(offset=>({distance,offset})))];
    let best=null;
    for(const candidate of options){
      if(typeof candidate.distance!=='number'||typeof candidate.offset!=='number')continue;
      const point=pointAt(edge.points,candidate.distance,candidate.offset);if(!point)continue;
      const exact=edge.rectForPosition?.(candidate);
      const rect=exact ? {x:exact.x-padding,y:exact.y-padding,w:exact.w+2*padding,h:exact.h+2*padding} : labelBox(point,edge.width,edge.height,padding);
      const boxes=occupied.reduce((n,b)=>n+(intersects(rect,b)?1:0),0);
      const lines=lineSegments.reduce((n,[a,b])=>n+(segmentHits(a,b,rect)?1:0),0);
      let ambiguous=false;
      if (spec.preferOwner) {
        const center={x:rect.x+rect.w/2,y:rect.y+rect.h/2};
        const own=lineDistance(center,edge);
        if (own>=12) ambiguous=(spec.lines || edges).some(line=>!line.control && line.id!==edge.id && lineDistance(center,line)<=Math.min(50,own-12));
      }
      const score=boxes*100000+lines*10000+(ambiguous?5000:0)+Math.abs(candidate.distance-current.distance)*100+Math.abs(candidate.offset-current.offset);
      if(!best || score<best.score)best={position:candidate,rect,score,boxes,lines};
    }
    if(best){occupied.push(best.rect); if(!edge.pinned)result[edge.id]=best.position; if(spec.report)spec.report.push({id:edge.id,pinned:!!edge.pinned,boxes:best.boxes,lines:best.lines});}
  }
  return result;
}
function toBox(element,viewport){
  const b=element.getBBox(),m=viewport.getCTM().inverse().multiply(element.getCTM());
  const p=[[b.x,b.y],[b.x+b.width,b.y],[b.x,b.y+b.height],[b.x+b.width,b.y+b.height]].map(([x,y])=>new DOMPoint(x,y).matrixTransform(m));
  const xs=p.map(v=>v.x),ys=p.map(v=>v.y);return {x:Math.min(...xs),y:Math.min(...ys),w:Math.max(...xs)-Math.min(...xs),h:Math.max(...ys)-Math.min(...ys)};
}
function samplePath(path,viewport){
  const len=path.getTotalLength(),m=viewport.getCTM().inverse().multiply(path.getCTM()),points=[];
  if(!Number.isFinite(len)||len<=0)return points;
  // Preserve orthogonal bends exactly. Uniform samples can cut across a corner
  // and miss a label that overlaps the real vertical or horizontal segment.
  const d=path.getAttribute?.('d') || '';
  if (/^[ML\d.,\s+\-eE]+$/.test(d) && (d.match(/M/g)||[]).length === 1) {
    const values=(d.match(/[+-]?(?:\d*\.\d+|\d+\.?\d*)(?:e[+-]?\d+)?/gi)||[]).map(Number);
    if(values.length>=4 && values.length%2===0){
      for(let i=0;i<values.length;i+=2)points.push(new DOMPoint(values[i],values[i+1]).matrixTransform(m));
      return points;
    }
  }
  for(let i=0;i<=32;i++){const p=path.getPointAtLength(len*i/32).matrixTransform(m);points.push({x:p.x,y:p.y});}
  return points;
}
// Move generated equipment/control labels, never the user's annotation or its content.
function chooseUnitLabelShift(box,lines,obstacles) {
  const padded=r=>({x:r.x-4,y:r.y-4,w:r.w+8,h:r.h+8});
  const hits=r=>lines.some(line=>line.points.slice(1).some((p,i)=>segmentHits(line.points[i],p,padded(r))));
  if(!hits(box)&&!obstacles.some(other=>intersects(padded(box),other)))return 0;
  for(const dx of [30,-30,60,-60,90,-90,120,-120]){
    const moved={...box,x:box.x+dx};
    if(!hits(moved)&&!obstacles.some(other=>intersects(padded(moved),other)))return dx;
  }
  return 0;
}
function chooseUnitLabelOffset(box,lines,obstacles) {
  const padded=r=>({x:r.x-4,y:r.y-4,w:r.w+8,h:r.h+8});
  const clear=r=>!lines.some(line=>line.points.slice(1).some((p,i)=>segmentHits(line.points[i],p,padded(r)))) &&
    !obstacles.some(other=>intersects(padded(r),other));
  if(clear(box))return {x:0,y:0};
  const dx=chooseUnitLabelShift(box,lines,obstacles);
  if(dx)return {x:dx,y:0};
  for(const dy of [24,-24,40,-40,60,-60,90,-90,120,-120])
    if(clear({...box,y:box.y+dy}))return {x:0,y:dy};
  return {x:0,y:0,unresolved:true};
}
function placeUnitLabels(graph,container) {
  const viewport=container.querySelector('.x6-graph-svg-viewport');if(!viewport)return false;
  const nodes=graph.getNodes(),streams=graph.getEdges().filter(e=>['stream','pfd-signal','pfd-lead'].includes(e.getData()?.entityKind));
  if(nodes.length>100||streams.length>400)return false;
  const lines=[];
  for(const edge of streams){try{const el=graph.findViewByCell(edge)?.container,path=el?.querySelector('path[pointer-events="none"]');
    const points=path&&samplePath(path,viewport);if(points?.length>=2)lines.push({points});}catch(_) {return false;}}
  if(lines.length!==streams.length)return false;
  for(const node of nodes){
    if(node.getAngle?.())return false;
    const {x,y}=node.position();
    for(const port of node.getData()?.portPositions || [])if(Array.isArray(port.lead)&&port.lead.length>=2)
      lines.push({points:port.lead.map(([px,py])=>({x:x+px,y:y+py}))});
  }
  const textBoxes=[];
  for(const node of nodes){const el=graph.findViewByCell(node)?.container;if(!el)continue;
    for(const text of el.querySelectorAll('text'))try{const box=toBox(text,viewport);if(box.w&&box.h)textBoxes.push({node,text,box});}catch(_) {return false;}}
  let changed=false;
  for(const node of nodes){
    if(!['unit','pfd-control'].includes(node.getData()?.entityKind))continue;
    const texts=textBoxes.filter(item=>item.node===node),name=texts.at(-1);
    if(!name)continue;
    const obstacles=nodes.filter(other=>other!==node).map(other=>{const b=other.getBBox();return {x:b.x,y:b.y,w:b.width,h:b.height};})
      .concat(textBoxes.filter(other=>other!==name).map(other=>other.box));
    const shift=chooseUnitLabelOffset(name.box,lines,obstacles);if(!shift.x&&!shift.y)continue;
    const x=node.attr('label/x'),y=node.attr('label/y');
    if(x!=null && typeof x!=='number' || y!=null && typeof y!=='number')continue;
    node.attr('label/x',(x||0)+shift.x);node.attr('label/y',(y||0)+shift.y);
    name.box={...name.box,x:name.box.x+shift.x,y:name.box.y+shift.y};changed=true;
  }
  return changed;
}
function autoPlace(graph,container,manual,onBadges) {
  const viewport=container.querySelector('.x6-graph-svg-viewport'); if(!viewport)return {};
  const streams=graph.getEdges().filter(e=>e.getData()?.entityKind==='stream');
  if(streams.length>80)return {};
  const obstacles=graph.getNodes().map(n=>{const b=n.getBBox();return {x:b.x,y:b.y,w:b.width,h:b.height};});
  for(const text of container.querySelectorAll('.x6-node text'))try{const b=toBox(text,viewport);if(b.w&&b.h)obstacles.push(b);}catch(_){}
  const elements=new Map(Array.from(container.querySelectorAll('.x6-edge')).map(e=>[e.getAttribute('data-cell-id'),e]));
  const edges=[],badges=[];
  for(const edge of streams){
    const element=elements.get(edge.id), path=element?.querySelector('path[pointer-events="none"]'), text=element?.querySelector('.x6-edge-label text');
    if(!path||!text)continue;
    try{const box=toBox(text,viewport),label=edge.getLabels()[0];
      const points=samplePath(path,viewport),pinned=Object.prototype.hasOwnProperty.call(manual || {},edge.id);
      const position=label?.position || {distance:0.5,offset:0};let rectForPosition;
      try {
        const view=graph.findViewByCell(edge),group=text.closest('.x6-edge-label'),local=toBox(text,group);
        const rectFor=next=>transformBox(view.getLabelTransformationMatrix({...position,...next}),local);
        const current=rectFor(position);
        if(current && ['x','y','w','h'].every(k=>Math.abs(current[k]-box[k])<2))rectForPosition=rectFor;
      } catch(error) { console.warn('物流文字变换无法测量',edge.id,error); }
      edges.push({id:edge.id,points,width:box.w,height:box.h,position,pinned,rectForPosition});
      if(pinned)obstacles.push(box);
      const badge=element.querySelector('.x6-edge-label[data-index="1"] rect');
      if(badge){
        const position=edge.getLabels()[1]?.position,distance=position?.distance;
        const group=badge.closest('.x6-edge-label'),badgeText=group?.querySelector('text');
        const actual=unionBoxes(toBox(badge,viewport),badgeText?toBox(badgeText,viewport):null);let candidates=[];
        const side=Number(badge.getAttribute('y'))<0?'above':'below';
        try {
          const view=graph.findViewByCell(edge),local=unionBoxes(toBox(badge,group),badgeText?toBox(badgeText,group):null);
          if(Number.isFinite(distance) && local.w>0 && local.h>0 && view?.getLabelTransformationMatrix) {
            const alternate={...local,y:-local.y-local.h};
            candidates=[distance,0.4,0.6,0.3,0.7,0.2,0.8,0.1,0.9].flatMap(d=>[side,side==='above'?'below':'above'].map(s=>({distance:d,side:s,rect:transformBox(view.getLabelTransformationMatrix({...position,distance:d}),s===side?local:alternate)})));
          }
        } catch(error) { console.warn('物流号自动避让未完成',edge.id,error); }
        const expected=candidates[0]?.rect;
        const pinnedBadge=Number.isFinite(manual?.[edge.id]?.badge_distance);
        // A saved badge stays fixed and remains an obstacle for automatic labels.
        if(pinnedBadge && actual.w&&actual.h)obstacles.push(actual);
        else if(expected && ['x','y','w','h'].every(k=>Math.abs(expected[k]-actual[k])<2))badges.push({id:edge.id,distance,side,candidates});
        else if(actual.w&&actual.h)obstacles.push(actual);
      }
    }catch(error){console.warn('自动标注测量失败',edge.id,error);}
  }
  const lines=[...edges];
  for (const edge of graph.getEdges()) {
    if (!['pfd-signal','pfd-lead'].includes(edge.getData()?.entityKind)) continue;
    const path=elements.get(edge.id)?.querySelector('path[pointer-events="none"]');
    if(path)lines.push({id:edge.id,points:samplePath(path,viewport),control:true});
  }
  const badgeChoices=chooseBadgePositions({edges:badges,lines,obstacles,padding:4});
  for(const edge of streams){const next=badgeChoices[edge.id];if(!next)continue;obstacles.push(next.rect);
    const labels=edge.getLabels(),badge=labels[1],above=next.side==='above';
    if(badge && (next.distance!==badge.position.distance || (badge.attrs.body.y<0)!==above)) {
      const height=badge.attrs.body.height;
      edge.setLabels([labels[0],{...badge,position:{...badge.position,distance:next.distance},attrs:{...badge.attrs,
        leader:{...badge.attrs.leader,y2:above?-8:8},body:{...badge.attrs.body,y:above?-8-height:8},
        label:{...badge.attrs.label,y:above?-8-height/2:8+height/2}}},...labels.slice(2)]);
    }
  }
  if(onBadges)onBadges(Object.fromEntries(streams.flatMap(edge=>{
    const distance=edge.getLabels()[1]?.position?.distance;
    return Number.isFinite(distance)?[[edge.id,distance]]:[];
  })));
  const choices=choosePositions({edges,lines,obstacles,preferOwner:true,padding:6});
  for(const edge of streams){const next=choices[edge.id];if(!next)continue;const labels=edge.getLabels();if(!labels[0])continue;
    if(JSON.stringify(labels[0].position)!==JSON.stringify(next))edge.setLabels([{...labels[0],position:next},...labels.slice(1)]);
  }
  return choices;
}
// Counting label elements is insufficient: numbered streams have two labels,
// so half the streams can meet the count while the rest are not rendered.
function streamsRendered(graph,container) {
  const streams=graph.getEdges().filter(e=>e.getData()?.entityKind==='stream');
  const elements=new Map(Array.from(container.querySelectorAll('.x6-edge')).map(e=>[e.getAttribute('data-cell-id'),e]));
  return streams.every(edge=>{
    const el=elements.get(edge.id),labels=edge.getLabels();
    if(!el||!labels[0]||!el.querySelector('.x6-edge-label[data-index="0"] text'))return false;
    if(labels[1]&&!el.querySelector('.x6-edge-label[data-index="1"] rect'))return false;
    const path=el.querySelector('path[pointer-events="none"]');
    try { return !!path && Number.isFinite(path.getTotalLength()) && path.getTotalLength()>0; }
    catch(_) { return false; }
  });
}
function mountAutoPlace(graph,container,getManual,onPositions) {
  let frame=0,timer=0,disposed=false,pending=false;
  const schedule=()=>{
    pending=true;
    cancelAnimationFrame(frame);
    clearTimeout(timer);
    let attempts=0, moves=0;
    const measure=()=>{
      if(disposed)return;
      if(!streamsRendered(graph,container)){
        if(++attempts<120)frame=requestAnimationFrame(measure);
        else {pending=false;onPositions({});}
        return;
      }
      pending=false;
      try { if(moves++<12 && placeUnitLabels(graph,container)){frame=requestAnimationFrame(()=>{frame=requestAnimationFrame(measure);});return;}
        let badges={};const positions=autoPlace(graph,container,getManual(),next=>{badges=next;});onPositions(positions,badges); }
      catch (error) { console.warn('自动标注整理未完成',error); onPositions({}); }
    };
    timer=setTimeout(()=>{frame=requestAnimationFrame(()=>{frame=requestAnimationFrame(measure);});},120);
  };
  const rendered=()=>{if(pending)schedule();};
  graph.on('node:moved',schedule);graph.on('edge:change:vertices',schedule);graph.on('aspen:layer-restored',schedule);
  graph.on('render:done',rendered);
  return {schedule,dispose:()=>{disposed=true;clearTimeout(timer);cancelAnimationFrame(frame);graph.off('node:moved',schedule);graph.off('edge:change:vertices',schedule);graph.off('aspen:layer-restored',schedule);graph.off('render:done',rendered);}};
}
module.exports={choosePositions,chooseBadgePositions,chooseUnitLabelShift,chooseUnitLabelOffset,placeUnitLabels,badgeBox,transformBox,pointAt,segmentHits,autoPlace,streamsRendered,mountAutoPlace,toBox,samplePath};
