/* Pick a bounded orthogonal corridor for proposed utility-control signals. */
function segments(points) { return points.slice(1).map((p,i)=>[points[i],p]); }
function overlap(a,b,c,d,tolerance) {
  const av=Math.abs(a.x-b.x)<.01, cv=Math.abs(c.x-d.x)<.01;
  const ah=Math.abs(a.y-b.y)<.01, ch=Math.abs(c.y-d.y)<.01;
  if(av && cv && Math.abs(a.x-c.x)<tolerance)
    return Math.max(0,Math.min(Math.max(a.y,b.y),Math.max(c.y,d.y))-Math.max(Math.min(a.y,b.y),Math.min(c.y,d.y)));
  if(ah && ch && Math.abs(a.y-c.y)<tolerance)
    return Math.max(0,Math.min(Math.max(a.x,b.x),Math.max(c.x,d.x))-Math.max(Math.min(a.x,b.x),Math.min(c.x,d.x)));
  return 0;
}
function crossing(a,b,c,d) {
  const av=Math.abs(a.x-b.x)<.01,cv=Math.abs(c.x-d.x)<.01;
  if(av===cv)return false;
  const [v,w,h,k]=av?[a,b,c,d]:[c,d,a,b];
  return v.x>Math.min(h.x,k.x) && v.x<Math.max(h.x,k.x) && h.y>Math.min(v.y,w.y) && h.y<Math.max(v.y,w.y);
}
function hitsBox(a,b,box) {
  if(Math.abs(a.x-b.x)<.01) return a.x>box.x && a.x<box.x+box.width && Math.max(a.y,b.y)>box.y && Math.min(a.y,b.y)<box.y+box.height;
  if(Math.abs(a.y-b.y)<.01) return a.y>box.y && a.y<box.y+box.height && Math.max(a.x,b.x)>box.x && Math.min(a.x,b.x)<box.x+box.width;
  return true;
}
function chooseSignalRoute(a,b,lines,boxes,tolerance=12,cascade=false) {
  const offsets=[60,120,180,260,360,500,700,920,1120];
  const ys=[...offsets.map(v=>Math.min(a.y,b.y)-v),...offsets.map(v=>Math.max(a.y,b.y)+v)];
  const xs=[...offsets.map(v=>Math.min(a.x,b.x)-v),...offsets.map(v=>Math.max(a.x,b.x)+v)];
  const choices=[];
  if(cascade) {
    // A secondary controller receives the remote setpoint and sends a valve
    // command. Reserve short and intermediate corridors between its terminals.
    ys.unshift((a.y+b.y)/2);xs.unshift((a.x+b.x)/2);
    choices.push([{x:a.x,y:b.y}],[{x:b.x,y:a.y}]);
  }
  choices.push(...ys.map(y=>[{x:a.x,y},{x:b.x,y}]),...xs.map(x=>[{x,y:a.y},{x,y:b.y}]));
  // A single corridor cannot avoid an obstacle that occupies the initial or
  // final leg. Try a second bend before entering the corridor as well.
  for(const x of xs)for(const y of ys) {
    choices.push([{x,y:a.y},{x,y},{x:b.x,y}]);
    choices.push([{x:a.x,y},{x,y},{x,y:b.y}]);
  }
  let best=null;
  for(const vertices of choices) {
    const points=[a,...vertices,b],segs=segments(points);let score=0;
    for(const [p,q] of segs) {
      score+=Math.abs(p.x-q.x)+Math.abs(p.y-q.y);
      for(const [c,d] of lines) {
        const amount=overlap(p,q,c,d,tolerance);
        if(amount>2)score+=100000+amount*100;
        else if(crossing(p,q,c,d))score+=8000;
      }
      for(const box of boxes)if(hitsBox(p,q,box))score+=100000;
    }
    if(!best || score<best.score) best={vertices,score};
  }
  return best.vertices;
}
function utilitySignalRouter(vertices, _options, view) {
  if(vertices?.length)return vertices;
  // X6 calculates the current anchors before routing, but sourcePoint and
  // targetPoint are only updated *after* the router returns. Using the latter
  // leaves the first or last segment diagonal after an anchored node moves.
  const a=view.sourceAnchor,b=view.targetAnchor,graph=view.graph;
  if(!a || !b || ![a.x,a.y,b.x,b.y].every(Number.isFinite))return [];
  const lines=[];
  for(const edge of graph.getEdges()) {
    const kind=edge.getData()?.entityKind;
    // Earlier signals keep their lanes. A stable order avoids recursive
    // rerouting while keeping adjacent independent control paths distinct.
    if(kind==='pid-signal' ? String(edge.id)>=String(view.cell.id) : !['stream','pid-utility-pipe'].includes(kind)) continue;
    const routed=graph.findViewByCell(edge);
    const points=[routed?.sourcePoint,...(routed?.routePoints || []),routed?.targetPoint];
    if(points.length>=2 && points.every(p=>p && Number.isFinite(p.x) && Number.isFinite(p.y)))lines.push(...segments(points));
  }
  const source=view.cell.getSource()?.cell,target=view.cell.getTarget()?.cell;
  const cascade=graph.getEdges().some(edge=>edge!==view.cell && edge.getData()?.entityKind==='pid-signal' &&
    (edge.getSource()?.cell===target || edge.getTarget()?.cell===source));
  const boxes=graph.getNodes().filter(n=>{
    const data=n.getData();
    return ['unit','pid-item','pid-utility','pid-relief'].includes(data?.entityKind) &&
      (n.id!==source && n.id!==target || data.kind==='instrument' && (data.inlineAnchor || data.equipmentAnchor));
  }).map(n=>{
      const position=n.getPosition(),size=n.getSize(),data=n.getData();
      // The terminal lies on the circumference. Its first leg must leave the
      // bubble even when a shorter route would reverse through the lettering.
      if(data?.kind==='instrument' && (data.inlineAnchor || data.equipmentAnchor))
        return {x:position.x+13,y:position.y+7,width:50,height:50};
      // Inline nodes have oversized hit targets. Avoid the visible fitting,
      // not the entire hit target, which would make valid corridors impossible.
      return data?.kind==='valve' && data?.inlineAnchor
        ? {x:position.x+17,y:position.y+(data.controlled?17:20),width:62,height:64}
        : {...position,...size};
    });
  return chooseSignalRoute(a,b,lines,boxes,12,cascade);
}
module.exports={chooseSignalRoute,utilitySignalRouter};
