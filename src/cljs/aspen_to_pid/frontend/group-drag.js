// Group movement changes drawing coordinates only. Process connections and manual routes are not changed.
const LIMIT = 1000000;
function begin(graph, selectedIds, anchor, canMove) {
  if (!anchor || anchor.getData()?.entityKind !== 'unit' || !selectedIds.includes(anchor.getData().entityId)) return null;
  const unique = [...new Set(selectedIds)];
  if (unique.length < 2) return null;
  const nodes = unique.map(id => graph.getCellById(`unit:${id}`));
  if (nodes.some((node, i) => !node || node.getData()?.entityKind !== 'unit' || node.getData().entityId !== unique[i] ||
      !node.isVisible() || !canMove(node))) return null;
  const points = nodes.map(node => ({node, ...node.getPosition()}));
  if (points.some(p => ![p.x, p.y].every(n => Number.isFinite(n) && Math.abs(n) <= LIMIT))) return null;
  const start = points.find(p => p.node.id === anchor.id);
  return start ? {anchor, start, points} : null;
}
function move(session) {
  const current = session.anchor.getPosition();
  const limitDelta = (axis, requested) => {
    const low = Math.max(...session.points.map(p => -LIMIT - p[axis]));
    const high = Math.min(...session.points.map(p => LIMIT - p[axis]));
    return Math.max(low, Math.min(high, requested));
  };
  const dx = limitDelta('x', current.x - session.start.x);
  const dy = limitDelta('y', current.y - session.start.y);
  for (const p of session.points) p.node.setPosition(p.x + dx, p.y + dy);
}
function positions(session) {
  return Object.fromEntries(session.points.map(({node}) => [node.id, node.getPosition()]));
}
module.exports = {begin, move, positions};
