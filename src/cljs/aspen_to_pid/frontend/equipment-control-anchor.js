/* A proposed instrument tap follows an equipment outline, not a process pipe.
   The selected point is graphical only; it is not an approved nozzle. */
function outlinePoint(node, anchor) {
  const data = typeof node?.getData === 'function' ? node.getData() : node?.data;
  const pos = typeof node?.getPosition === 'function' ? node.getPosition() : node;
  const paths = data?.engineeringGeometry?.paths;
  if (!Array.isArray(paths) || !paths.length || !Number.isFinite(pos?.x) || !Number.isFinite(pos?.y)) return null;
  const all = paths.flat().filter(p => Array.isArray(p) && p.length >= 2 && p.every(Number.isFinite));
  if (!all.length || !Number.isFinite(anchor?.fraction) || anchor.fraction < 0 || anchor.fraction > 1) return null;
  const horizontal = anchor.side === 'left' || anchor.side === 'right';
  if (!horizontal && anchor.side !== 'top' && anchor.side !== 'bottom') return null;
  const along = all.map(p => p[horizontal ? 1 : 0]);
  const cut = Math.min(...along) + (Math.max(...along) - Math.min(...along)) * anchor.fraction;
  const intersections = [];
  for (const path of paths) for (let i=1; i<path.length; i++) {
    const a=path[i-1], b=path[i];
    if (![...a,...b].every(Number.isFinite)) continue;
    const aa=a[horizontal?1:0], bb=b[horizontal?1:0], oa=a[horizontal?0:1], ob=b[horizontal?0:1];
    if (cut < Math.min(aa,bb)-1e-8 || cut > Math.max(aa,bb)+1e-8) continue;
    if (Math.abs(bb-aa)<1e-8) { if (Math.abs(cut-aa)<1e-8) intersections.push(oa,ob); }
    else intersections.push(oa+(ob-oa)*(cut-aa)/(bb-aa));
  }
  if (!intersections.length) return null;
  const edge = (anchor.side === 'left' || anchor.side === 'top') ? Math.min(...intersections) : Math.max(...intersections);
  return horizontal ? {x:pos.x+edge,y:pos.y+cut} : {x:pos.x+cut,y:pos.y+edge};
}
function placement(node, anchor) {
  const base=outlinePoint(node,anchor);
  if (!base || !Number.isFinite(anchor?.dx) || !Number.isFinite(anchor?.dy)) return null;
  return {base, point:{x:base.x+anchor.dx,y:base.y+anchor.dy}};
}
function project(node, anchor, point) {
  const base=outlinePoint(node,anchor);
  if (!base || !Number.isFinite(point?.x) || !Number.isFinite(point?.y)) return null;
  const round = value => Math.round(Math.max(-1000,Math.min(1000,value))*100)/100;
  return {...anchor,dx:round(point.x-base.x),dy:round(point.y-base.y)};
}
module.exports={outlinePoint,placement,project};
