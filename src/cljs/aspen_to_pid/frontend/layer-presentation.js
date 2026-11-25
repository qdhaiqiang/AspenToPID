// Transient view settings only. Neither object data nor the saved drawing is changed.
const { refreshAfterNodeMove } = require('./adaptive-router.js');
const pendingRefresh = new WeakMap();
function layerFor(cell) {
  const kind = cell?.getData()?.entityKind;
  if (kind === 'unit' || kind === 'boundary' || kind === 'junction') return 'equipment';
  if (['stream', 'pfd-control', 'pfd-lead', 'pfd-signal'].includes(kind)) return 'streams';
  if (kind === 'annotation' || kind === 'annotation-text') return 'annotations';
  return null;
}
function locked(cell, settings) {
  const layer = layerFor(cell);
  return !!(layer && settings?.[layer]?.locked);
}
function cancelRefresh(graph) {
  const pending = pendingRefresh.get(graph);
  if (pending != null && typeof cancelAnimationFrame === 'function') cancelAnimationFrame(pending);
  pendingRefresh.delete(graph);
}
function apply(graph, settings) {
  if (!graph) return;
  let equipmentChanged = false, equipmentRestored = false;
  for (const cell of graph.getCells()) {
    const layer = layerFor(cell);
    if (!layer) continue;
    const visible = typeof cell.isVisible === 'function' ? cell.isVisible() : null;
    const shouldHide = !!settings?.[layer]?.hidden;
    if (layer === 'equipment' && visible !== null && visible === shouldHide) {
      equipmentChanged = true;
      if (!shouldHide) equipmentRestored = true;
    }
    if (shouldHide) cell.hide(); else cell.show();
    if (locked(cell, settings) && cell.isEdge()) cell.removeTools();
  }
  // X6 can route edges to a node's centre while its hidden port views are
  // being recreated. Refresh only the rendered routes after the ports return.
  if (equipmentChanged && typeof requestAnimationFrame === 'function' && typeof graph.getEdges === 'function') {
    cancelRefresh(graph);
    if (equipmentRestored) {
      const first = requestAnimationFrame(() => {
        const second = requestAnimationFrame(() => {
          pendingRefresh.delete(graph);
          refreshAfterNodeMove(graph);
          if (typeof graph.trigger === 'function') graph.trigger('aspen:layer-restored');
        });
        pendingRefresh.set(graph, second);
      });
      pendingRefresh.set(graph, first);
    }
  }
}
module.exports = { layerFor, locked, apply, cancelRefresh };
