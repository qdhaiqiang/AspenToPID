/* Version 1 for pfd-symbol-v1 snapshots. Add a new version for changes. */
function shellIntersection(points, axis, coordinate, takeMax) {
  const fixed = axis === 'x' ? 0 : 1, other = 1 - fixed, hits = [];
  for (let i = 1; i < points.length; i++) {
    const a = points[i - 1], b = points[i], delta = b[fixed] - a[fixed];
    if (Math.abs(delta) < 1e-9) {
      if (Math.abs(coordinate - a[fixed]) < 1e-9) hits.push(a[other], b[other]);
      continue;
    }
    const t = (coordinate - a[fixed]) / delta;
    if (t >= -1e-9 && t <= 1 + 1e-9) hits.push(a[other] + t * (b[other] - a[other]));
  }
  return hits.length ? (takeMax ? Math.max(...hits) : Math.min(...hits)) : null;
}

function portGeometryV1(unit, engineering) {
  const height = engineering.height || 200;
  return unit.ports.map(p => {
    const side = p.side || (p.direction === 'in' ? 'left' : 'right');
    const peers = unit.ports.filter(q => (q.side || (q.direction === 'in' ? 'left' : 'right')) === side);
    const offset = p.offset ?? ((peers.indexOf(p) + 1) / (peers.length + 1));
    const x = side === 'left' ? 0 : side === 'right' ? 144 : 144 * offset;
    const y = side === 'top' ? 0 : side === 'bottom' ? height : height * offset;
    const shell = engineering.paths[0], xs = shell.map(q => q[0]), ys = shell.map(q => q[1]);
    const endY = side === 'top' || side === 'bottom' ? null : Math.max(engineering.portMinY, Math.min(engineering.portMaxY, y));
    const endX = side === 'top' || side === 'bottom' ? Math.max(Math.min(...xs), Math.min(Math.max(...xs), x))
      : (shellIntersection(shell, 'y', endY, side === 'right') ?? (side === 'left' ? engineering.left : engineering.right));
    const shellY = endY ?? (shellIntersection(shell, 'x', endX, side === 'bottom') ?? (side === 'top' ? Math.min(...ys) : Math.max(...ys)));
    const bendX = side === 'left' ? Math.max(5, endX - 16) : Math.min(139, endX + 16);
    const lead = side === 'left' || side === 'right'
      ? [[x,y], [bendX,y], [bendX,shellY], [endX,shellY]]
      : [[x,y], [x,(y + shellY) / 2], [endX,(y + shellY) / 2], [endX,shellY]];
    return { id: `port:${unit.id}:${p.id}`, side, x, y, endX, endY: shellY, lead };
  });
}

module.exports = { portGeometryV1 };
