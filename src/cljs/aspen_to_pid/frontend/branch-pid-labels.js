/* Bounded display-only label placement for branch P&ID candidates. */
const {choosePositions,chooseBadgePositions,badgeBox,segmentHits,toBox,samplePath,transformBox} = require('./auto-labels.js');

function placeBranchPidLabels(graph, container, manual = {}) {
  manual = manual || {};
  const viewport = container.querySelector('.x6-graph-svg-viewport');
  if (!viewport) return {complete:false, reason:'画布尚未完成渲染'};
  const graphEdges = graph.getEdges();
  if (graphEdges.length > 120) return {complete:false, reason:'线路数量超过自动标注上限'};
  const elements = new Map(Array.from(container.querySelectorAll('.x6-edge')).map(e=>[e.getAttribute('data-cell-id'),e]));
  const obstacles = graph.getNodes().map(n=>{const b=n.getBBox();return {x:b.x,y:b.y,w:b.width,h:b.height};});
  try {
    for (const text of container.querySelectorAll('.x6-node text')) { const b=toBox(text,viewport);if(b.w&&b.h)obstacles.push(b); }
    for (const text of container.querySelectorAll('.x6-edge-label text')) {
      const cell=text.closest('.x6-edge'),edge=cell&&graph.getCellById(cell.getAttribute('data-cell-id'));
      if (edge && !['stream','pid-stream','pid-signal'].includes(edge.getData()?.entityKind)) {const b=toBox(text,viewport);if(b.w&&b.h)obstacles.push(b);}
    }
    const baseObstacles=[...obstacles], lines=[], edges=[], badges=[], fixedBadges=[], badgeUnresolved=[];
    for (const edge of graphEdges) {
      const element=elements.get(edge.id), path=element?.querySelector('path[pointer-events="none"]');
      if (!path) return {complete:false, reason:'部分线路未能测量'};
      const points=samplePath(path,viewport);if(points.length<2) return {complete:false, reason:'部分线路未能测量'};
      lines.push({points});
      const data=edge.getData() || {}, text=element?.querySelector('.x6-edge-label text');
      if (!['stream','pid-stream','pid-signal'].includes(data.entityKind)) continue;
      const labels=edge.getLabels();
      if (labels.length && !text) return {complete:false, reason:'部分标注尚未渲染'};
      if (!text) continue;
      const box=toBox(text,viewport), label=labels[0];
      if (!(box.w>0 && box.h>0)) return {complete:false, reason:'部分标注未能测量'};
      const position=label?.position || {distance:0.5,offset:0};let rectForPosition;
      try {
        const view=graph.findViewByCell(edge),group=text.closest('.x6-edge-label'),local=toBox(text,group);
        const rectFor=next=>transformBox(view.getLabelTransformationMatrix({...position,...next}),local);
        const current=rectFor(position);
        if(current && ['x','y','w','h'].every(k=>Math.abs(current[k]-box[k])<2))rectForPosition=rectFor;
      } catch (_) { /* A measured fallback remains available. */ }
      // Preserve manually fixed badges; place other badges before arranging labels.
      const badge=element.querySelector('.x6-edge-label[data-index="1"] rect');
      if (labels[1] && !badge) return {complete:false, reason:'部分编号尚未渲染'};
      if (badge) {
        const badgePosition=labels[1]?.position, distance=badgePosition?.distance;
        const width=Number(badge.getAttribute('width')),height=Number(badge.getAttribute('height'));
        const actual=toBox(badge,viewport), manualEntry=manual[edge.id] || manual[`stream:${data.entityId}`];let candidates=[];
        if (!(actual.w>0 && actual.h>0)) return {complete:false, reason:'部分编号尚未渲染'};
        try {
          const view=graph.findViewByCell(edge);
          if(Number.isFinite(distance) && width>0 && height>0 && view?.getLabelTransformationMatrix)
            candidates=[distance,0.4,0.6,0.3,0.7,0.2,0.8,0.1,0.9].map(d=>({distance:d,rect:badgeBox(view.getLabelTransformationMatrix({...badgePosition,distance:d}),width,height)}));
        } catch (_) { /* Keep the current badge when it cannot be measured. */ }
        const expected=candidates[0]?.rect;
        if (Number.isFinite(manualEntry?.badge_distance) && actual.w&&actual.h){obstacles.push(actual);fixedBadges.push({id:edge.id,rect:actual});}
        else if(expected && ['x','y','w','h'].every(k=>Math.abs(expected[k]-actual[k])<2))
          badges.push({id:edge.id,distance,candidates:candidates.map(({distance,rect})=>({distance,rect:rect&&{x:rect.x-6,y:rect.y-6,w:rect.w+12,h:rect.h+12}}))});
        else if(actual.w&&actual.h){obstacles.push(actual);badgeUnresolved.push(edge.id);}
      }
      edges.push({id:edge.id,points,width:box.w,height:box.h,position,rectForPosition,
                  pinned:Object.hasOwn(manual,edge.id) || Object.hasOwn(manual,`stream:${data.entityId}`)});
    }
    if (edges.length>30 || lines.reduce((n,line)=>n+line.points.length-1,0)>3000)
      return {complete:false, reason:'标注计算达到规模上限'};
    const overlaps=(a,b)=>a.x<b.x+b.w && a.x+a.w>b.x && a.y<b.y+b.h && a.y+a.h>b.y;
    for (const fixed of fixedBadges) {
      const boxes=baseObstacles.some(box=>overlaps(fixed.rect,box));
      const otherBadge=fixedBadges.some(other=>other!==fixed && overlaps(fixed.rect,other.rect));
      const line=lines.some(edge=>edge.points.slice(1).some((point,index)=>segmentHits(edge.points[index],point,fixed.rect)));
      if(boxes || otherBadge || line)badgeUnresolved.push(fixed.id);
    }
    const badgeChoices=chooseBadgePositions({edges:badges,lines,obstacles,keepOnConflict:true});
    for (const edge of graphEdges) {
      const next=badgeChoices[edge.id];if(!next)continue;
      const labels=edge.getLabels();
      if(next.score>=10000) {
        // Do not replace one known collision with another; keep the saved position and flag it.
        const element=elements.get(edge.id),badge=element?.querySelector('.x6-edge-label[data-index="1"] rect');
        if(badge){const actual=toBox(badge,viewport);if(actual.w&&actual.h)obstacles.push(actual);}
        badgeUnresolved.push(edge.id);continue;
      }
      obstacles.push(next.rect);
      if(labels[1] && next.distance!==labels[1].position.distance)
        edge.setLabels([labels[0],{...labels[1],position:{...labels[1].position,distance:next.distance}},...labels.slice(2)]);
    }
    const offsets=[35,-35,65,-65,95,-95,130,-130,165,-165,200,-200,240,-240,280,-280];
    const report=[], choices=choosePositions({edges,obstacles,lines,report,offsets});
    for (const edge of graphEdges) {
      const next=choices[edge.id];if(!next)continue;
      const labels=edge.getLabels();if(labels[0] && JSON.stringify(labels[0].position)!==JSON.stringify(next))
        edge.setLabels([{...labels[0],position:next},...labels.slice(1)]);
    }
    return {complete:true, unresolved:[...new Set([...badgeUnresolved,...report.filter(r=>r.boxes || r.lines).map(r=>r.id)])], checked:report.length};
  } catch (error) { return {complete:false, reason:`标注测量失败：${error.message}`}; }
}
module.exports={placeBranchPidLabels};
