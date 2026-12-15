/* Keep explicitly pipe-anchored P&ID items on the actual rendered X6 route. */
const {pointAt, project} = require('./pfd-control-model.js');
const {routePoints, findSymbol, fitPath, defaultValve, actuatorGlyph} = require('./pfd-control-layer.js');
const equipmentAnchor = require('./equipment-control-anchor.js');
const {vectorFitting,vectorTransform} = require('./utility-symbols.js');
const {segmentHits} = require('./auto-labels.js');

function inline(item) { return !!(item?.pfd_anchor || item?.equipment_anchor) && !item.position && item.status !== 'rejected'; }
function center(item) { return item.kind === 'valve' ? {x:48,y:50} : {x:38,y:32}; }
function bubbleLeadAnchor(pos, tap) {
  const dx=tap.x-(pos.x+38), dy=tap.y-(pos.y+32), length=Math.hypot(dx,dy);
  return {name:'top',args:{dx:length?26*dx/length:0,dy:length?32+26*dy/length:6}};
}
function positionFor(item, points, unit) {
  const at = item.equipment_anchor ? equipmentAnchor.placement(unit,item.equipment_anchor)
    : pointAt(points, item.pfd_anchor.distance, item.pfd_anchor.offset);
  if (!at) return null;
  const c = center(item);
  return {x:at.point.x-c.x, y:at.point.y-c.y, base:at.base, angle:at.angle};
}
function rotatePath(path,angle) {
  if (Math.abs(Math.sin(angle*Math.PI/180)) <= Math.SQRT1_2) return path;
  return path.replace(/(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)/g,(_,x,y)=>
    `${(48-(Number(y)-50)).toFixed(2)},${(50+(Number(x)-48)).toFixed(2)}`);
}
function valvePath(item, angle) {
  return rotatePath(fitPath(findSymbol(item.symbol)?.path || defaultValve.path,{x:20,y:36,width:56,height:28}),angle);
}
function actuatorPath(angle) {
  return rotatePath(actuatorGlyph(false,true).replace(/(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)/g,
    (_,x,y)=>`${Number(x)+20},${Number(y)+20}`),angle);
}
function projectedAnchor(graph, item, node) {
  const p=node.getPosition(), c=center(item), at={x:p.x+c.x,y:p.y+c.y};
  if (item.equipment_anchor) return equipmentAnchor.project(graph.getCellById(`unit:${item.equipment_anchor.unit_id}`),item.equipment_anchor,at);
  const points=routePoints(graph,item.stream_id);
  return points && project(points,at,item.kind);
}
function valveTagPosition(tag, nodeId, pos, vertical, controlled, boxes, segments) {
  const width=Array.from(tag || '').reduce((sum,ch)=>sum+(ch.charCodeAt(0)>255?12:7.2),0);
  const right=x=>[86,x,'start'], left=x=>[10,x,'end'];
  const candidates=vertical ? [right(48),left(48),right(61),left(61),right(34),left(34),
       right(18),left(18),right(79),left(79),right(5),left(5)]
    : [...(controlled?[[63,8,'start'],[33,8,'end']]:[]),[48,9,'middle'],[48,91,'middle'],
       [66,18,'start'],[30,18,'end'],[66,82,'start'],[30,82,'end']];
  let best, least=Infinity;
  for(const [refX,refY,textAnchor] of candidates) {
    const x=pos.x+refX-(textAnchor==='start'?0:textAnchor==='middle'?width/2:width);
    const r={x:x-3,y:pos.y+refY-9,w:width+6,h:18};
    const hits=boxes.filter(b=>b.id!==nodeId && b.x<r.x+r.w && b.x+b.w>r.x && b.y<r.y+r.h && b.y+b.h>r.y).length
      +segments.filter(([a,b])=>segmentHits(a,b,r)).length;
    if(hits<least){least=hits;best={attrs:{refX,refY,textAnchor},box:r};}
    if(!hits)break;
  }
  boxes.push(best.box);
  return best.attrs;
}

function install(graph, items, options={}) {
  const bound=(items || []).filter(inline);
  let frame=0,disposed=false,dragging=null;
  const schedule=()=>{if(!disposed && !frame) frame=requestAnimationFrame(refresh);};
  function refresh() {
    frame=0;if(disposed)return;
    let moved=false;
    const boxes=graph.getNodes().map(n=>{
      const b=n.getBBox();return {id:n.id,x:b.x,y:b.y,w:b.width,h:b.height};
    });
    const segments=[];
    for(const e of graph.getEdges()){
      const v=graph.findViewByCell(e);
      const points=[v?.sourcePoint,...(v?.routePoints || []),v?.targetPoint];
      if(points.every(p=>p && Number.isFinite(p.x) && Number.isFinite(p.y)))
        for(let i=1;i<points.length;i++)segments.push([points[i-1],points[i]]);
    }
    for (const item of bound) {
      const node=graph.getCellById(`pid:${item.id}`),points=item.pfd_anchor && routePoints(graph,item.stream_id);
      const unit=item.equipment_anchor && graph.getCellById(`unit:${item.equipment_anchor.unit_id}`);
      const pos=(points || unit) && positionFor(item,points,unit);
      if(!node || !pos || dragging===item.id)continue;
      const current=node.getPosition();
      if(Math.abs(current.x-pos.x)>.05 || Math.abs(current.y-pos.y)>.05) {
        node.position(pos.x,pos.y,{pidInlineSync:true}); moved=true;
      }
      if(item.kind==='valve') {
        const vector=vectorFitting(item);
        const path=vector?'':valvePath(item,pos.angle);
        if(node.attr('glyph/d')!==path)node.attr('glyph/d',path);
        const vertical=Math.abs(Math.sin(pos.angle*Math.PI/180))>Math.SQRT1_2;
        const controlled=!!node.getData()?.controlled;
        const label=valveTagPosition(item.tag,node.id,pos,vertical,controlled,boxes,segments);
        for (const [key,value] of Object.entries(label))
          if(node.attr('name/'+key)!==value) node.attr('name/'+key,value);
        if(vector) for(let i=0;i<vector.elements.length;i++)
          if(node.attr(`vector${i}/transform`)!==vectorTransform(vertical)) node.attr(`vector${i}/transform`,vectorTransform(vertical));
        if(node.getData()?.controlled) {
          const actuator=actuatorPath(pos.angle);
          if(node.attr('actuator/d')!==actuator)node.attr('actuator/d',actuator);
          for(const edge of graph.getEdges()) if(edge.getData()?.entityKind==='pid-signal' && edge.getTarget()?.cell===node.id) {
            const target=edge.getTarget(),anchor=vertical?{name:'right',args:{dx:-18,dy:4}}:{name:'top',args:{dy:20}};
            if(JSON.stringify(target.anchor)!==JSON.stringify(anchor)) edge.setTarget({...target,anchor},{pidInlineSync:true});
          }
        }
        for(const [key,value] of Object.entries(vector ? {x:36,y:38,width:24,height:24} :
          vertical ? {x:34,y:22,width:28,height:56} : {x:20,y:36,width:56,height:28}))
          if(node.attr(`mask/${key}`)!==value)node.attr(`mask/${key}`,value);
      } else {
        const edge=graph.getCellById(`pid-lead:${item.id}`),source=edge?.getSource();
        if(edge && (Math.abs((source?.x??Infinity)-pos.base.x)>.05 || Math.abs((source?.y??Infinity)-pos.base.y)>.05))
          edge.setSource(pos.base,{pidInlineSync:true});
        if(edge){
          const target=edge.getTarget(),anchor=bubbleLeadAnchor(pos,pos.base);
          if(JSON.stringify(target.anchor)!==JSON.stringify(anchor))
            edge.setTarget({...target,magnet:'hit',anchor,connectionPoint:{name:'anchor'}},{pidInlineSync:true});
        }
        for(const signal of graph.getEdges()) if(signal.getData()?.entityKind==='pid-signal' && signal.getSource()?.cell===node.id) {
          const target=graph.getCellById(signal.getTarget()?.cell), targetPos=target?.getPosition(), size=target?.getSize();
          if(!targetPos || !size) continue;
          const dx=targetPos.x+size.width/2-(pos.x+38),dy=targetPos.y+size.height/2-(pos.y+32);
          const anchor=Math.abs(dx)>Math.abs(dy)
            ? dx>0?{name:'right',args:{dx:-12,dy:-16}}:{name:'left',args:{dx:12,dy:-16}}
            : dy>0?{name:'top',args:{dy:58}}:{name:'top',args:{dy:6}};
          const current=signal.getSource();
          if(JSON.stringify(current.anchor)!==JSON.stringify(anchor)) signal.setSource({...current,anchor},{pidInlineSync:true});
        }
      }
    }
    if(moved && options.onPositionChange) options.onPositionChange();
  }
  const changed=event=>{if(!event?.options?.pidInlineSync)schedule();};
  const down=({node})=>{if(bound.some(item=>node.id===`pid:${item.id}`))dragging=node.getData().entityId;};
  const up=()=>{if(dragging){dragging=null;schedule();}};
  graph.on('node:change:position',changed);graph.on('edge:change:vertices',changed);
  graph.on('edge:change:source',changed);graph.on('edge:change:target',changed);
  graph.on('render:done',schedule);graph.on('node:mousedown',down);graph.on('node:mouseup',up);
  schedule();
  return {refresh:schedule,dispose:()=>{disposed=true;if(frame)cancelAnimationFrame(frame);
    graph.off('node:change:position',changed);graph.off('edge:change:vertices',changed);
    graph.off('edge:change:source',changed);graph.off('edge:change:target',changed);
    graph.off('render:done',schedule);graph.off('node:mousedown',down);graph.off('node:mouseup',up);}};
}
module.exports={inline,center,bubbleLeadAnchor,positionFor,valvePath,actuatorPath,projectedAnchor,install};
