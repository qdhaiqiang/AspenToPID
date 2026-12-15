// Leave separate turning space for two different streams using facing ports.
// The waypoints guide one routing pass and are never stored as drawing vertices.
const opposite = {top:'bottom', bottom:'top', left:'right', right:'left'};

function unitPort(graph, terminal) {
  const node = graph.getCellById(terminal.cell);
  const data = node?.getData();
  const port = data?.entityKind === 'unit' && data.portPositions?.find(p => p.id === terminal.port);
  if (!port || !opposite[port.side]) return null;
  const box = node.getBBox();
  return {node, box, side:port.side, x:box.x + port.x, y:box.y + port.y};
}

function exitWaypoint(graph, edge, start, end) {
  const vertical = start.side === 'top' || start.side === 'bottom';
  const axis = vertical ? 'y' : 'x', across = vertical ? 'x' : 'y';
  const sign = start.side === 'top' || start.side === 'left' ? -1 : 1;
  let nearest = Infinity;
  for (const peer of graph.getNeighbors(start.node)) {
    if (peer.getData()?.entityKind !== 'unit') continue;
    const box = peer.getBBox();
    for (const port of peer.getData().portPositions || []) {
      if (port.side !== opposite[start.side] || Math.abs(box[across] + port[across] - start[across]) > 0.5) continue;
      const gap = sign * (box[axis] + port[axis] - start[axis]);
      if (gap <= 0 || gap >= nearest) continue;
      const used = graph.getConnectedEdges(peer).some(pipe => pipe.id !== edge.id &&
        pipe.getData()?.entityKind === 'stream' && [pipe.getSource(), pipe.getTarget()].some(t => t.cell === peer.id && t.port === port.id));
      if (used) nearest = gap;
    }
  }
  // Manhattan uses 18 units of padding and a 10-unit grid. Both turns need room.
  if (!Number.isFinite(nearest) || nearest < 84) return null;
  const turn = end[across] > start[across] ? 1 : -1;
  const extent = vertical ? start.box.width : start.box.height;
  return {[axis]:start[axis] + sign * Math.min(36, nearest / 3),
          [across]:start.box[across] + (turn > 0 ? extent : 0) + turn * 30};
}

function route(manhattan, context, vertices, args, view) {
  const {graph, cell} = view;
  if (!vertices.length && cell?.getData?.()?.entityKind === 'stream' && graph?.getNeighbors) {
    const source = unitPort(graph, cell.getSource()), target = unitPort(graph, cell.getTarget());
    if (source && target) {
      const hints = [exitWaypoint(graph, cell, source, target), exitWaypoint(graph, cell, target, source)].filter(Boolean);
      if (hints.length) {
        let blocked = false;
        const guided = manhattan.call(context, hints, {...args, snapToGrid:false,
          fallbackRouter:() => { blocked = true; return []; }}, view);
        if (!blocked) return guided;
      }
    }
  }
  return manhattan.call(context, vertices, args, view);
}

function install(drawing, manhattan) {
  for (const edge of drawing.edges) {
    if (edge.data?.entityKind !== 'stream' || edge.router?.name !== 'manhattan') continue;
    const {args} = edge.router;
    edge.router = function (vertices, _, view) { return route(manhattan, this, vertices, args, view); };
  }
  return drawing;
}

module.exports = {route, install};
