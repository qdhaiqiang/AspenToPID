// Visual orientation follows the explicit stream endpoints and current geometry.
// It never alters the process model or user-supplied route vertices.
function isBoundary(cell) { return cell?.getData?.()?.entityKind === 'boundary'; }
function pointsLeft(boundaryBox, peerBox, isInput) {
  const boundaryCenter = boundaryBox.x + boundaryBox.width / 2;
  const peerCenter = peerBox.x + peerBox.width / 2;
  return isInput ? boundaryCenter > peerCenter : boundaryCenter < peerCenter;
}
function path(top, mid, left, lower = 17) {
  return left
    ? `M 160 ${top} L 18 ${top} L 0 ${mid} L 18 ${mid+lower} L 160 ${mid+lower} Z M 0 ${mid} L 160 ${mid}`
    : `M 0 ${top} L 142 ${top} L 160 ${mid} L 142 ${mid+lower} L 0 ${mid+lower} Z M 0 ${mid} L 160 ${mid}`;
}
function boundaryEndpoints(graph, edge) {
  if (!graph?.getCellById || !edge?.getSourceCellId || !edge?.getTargetCellId) return [];
  const source = graph.getCellById(edge.getSourceCellId());
  const target = graph.getCellById(edge.getTargetCellId());
  if (!source || !target) return [];
  return [[source,target,true],[target,source,false]].filter(([node]) => isBoundary(node));
}
function routeArguments(graph, edge, args) {
  const result = {...args};
  for (const [node,peer,input] of boundaryEndpoints(graph, edge)) {
    const left = pointsLeft(node.getBBox(), peer.getBBox(), input);
    result[input ? 'startDirections' : 'endDirections'] = [input ? (left ? 'left' : 'right') : (left ? 'right' : 'left')];
  }
  return result;
}
function syncBoundarySymbols(graph, edge) {
  for (const [node,peer,input] of boundaryEndpoints(graph, edge)) {
    const left = pointsLeft(node.getBBox(), peer.getBBox(), input);
    const {boundaryTop: top, boundaryMid: mid} = node.getData();
    if (!Number.isFinite(top) || !Number.isFinite(mid)) continue;
    const nextPath = path(top, mid, left, node.getData().boundaryLower);
    if (node.attr('symbol/d') !== nextPath) node.attr('symbol/d', nextPath);
    const textX = left ? 85 : 75;
    if (node.attr('destination/refX') !== textX) node.attr('destination/refX', textX);
    if (node.attr('scope/refX') !== textX) node.attr('scope/refX', textX);
  }
}
module.exports = {pointsLeft, path, routeArguments, syncBoundarySymbols};
