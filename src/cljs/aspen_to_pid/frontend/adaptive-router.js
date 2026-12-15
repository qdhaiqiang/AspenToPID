const boundaryOrientation = require('./boundary-orientation.js');
const portExit = require('./port-exit-router.js');
// X6's Manhattan router falls back to an obstacle-unaware orthogonal router.
// Keep every user-supplied vertex when retrying a failed route.
function preservesWaypoints(route, vertices) {
  if (!Array.isArray(route)) return false;
  let index = 0;
  for (const vertex of vertices) {
    if (!Number.isFinite(vertex.x) || !Number.isFinite(vertex.y)) return false;
    // X6's Manhattan router rounds coordinates to one decimal place.
    while (index < route.length && !(Number.isFinite(route[index]?.x) && Number.isFinite(route[index]?.y) &&
      Math.abs(route[index].x - vertex.x) <= 0.1 && Math.abs(route[index].y - vertex.y) <= 0.1)) index++;
    if (index === route.length) return false;
    index++;
  }
  return true;
}
function installAdaptiveFallback(drawing, presets) {
  for (const edge of drawing.edges || []) {
    if (edge.router?.name !== 'manhattan') continue;
    const originalArgs = { ...(edge.router.args || {}) };
    // A router function lets us clear the status on every recalculation; the
    // flag describes the current view only and is never saved as process data.
    edge.router = function (vertices, _unused, edgeView) {
      const args = boundaryOrientation.routeArguments(edgeView.graph, edgeView.cell, originalArgs);
      // Inline valves and stream-anchored instruments must not become
      // obstacles to the pipe they are bound to (or to unrelated pipes).
      const controls = (edgeView.graph?.getNodes?.() || [])
        .filter(node => node.getData()?.entityKind === 'pfd-control').map(node => node.id);
      if (controls.length) args.excludeNodes = [...(args.excludeNodes || []), ...controls];
      let usedFallback = false;
      const orth = function (points, options, view) {
        usedFallback = true;
        return presets.orth.call(this, points, options, view);
      };
      const fallback = function (points, options, view) {
        if (points.length) {
          // Coarse searches can otherwise snap intermediate points to a grid.
          // Accept only an explicit successful route that preserves the
          // original waypoints in order; otherwise retain the old fallback.
          for (const step of [20, 30]) {
            let failed = false;
            const retry = { ...args, padding: 5, step, snapToGrid: false,
              fallbackRouter: () => { failed = true; return []; } };
            delete retry.previousDirectionAngle;
            const route = presets.manhattan.call(this, points, retry, view);
            if (!failed && preservesWaypoints(route, points)) return route;
          }
          return orth.call(this, points, options, view);
        }
        // Long runs can exhaust the fine-grid search. Recreate options from the
        // original arguments: `options` already contains resolved directions
        // for the old grid step and cannot safely be reused with a new step.
        const coarse30 = function (p, _o, v) {
          if (p.length) return orth.call(this, p, _o, v);
          const retry = { ...args, padding: 5, step: 30, fallbackRouter: orth };
          delete retry.previousDirectionAngle;
          return presets.manhattan.call(this, p, retry, v);
        };
        const coarse20 = function (p, _o, v) {
          if (p.length) return orth.call(this, p, _o, v);
          const retry = { ...args, padding: 5, step: 20, fallbackRouter: coarse30 };
          delete retry.previousDirectionAngle;
          return presets.manhattan.call(this, p, retry, v);
        };
        const retry = { ...options, padding: 5, fallbackRouter: coarse20 };
        delete retry.previousDirectionAngle;
        return presets.manhattan.call(this, points, retry, view);
      };
      try {
        // X6 snaps the final route to the graph grid by default, including
        // user-supplied vertices. Preserve their coordinates from the first
        // attempt and verify the result before accepting it.
        const options = { ...args, ...(vertices.length ? { snapToGrid: false } : {}), fallbackRouter: fallback };
        const route = portExit.route(presets.manhattan, this, vertices, options, edgeView);
        if (vertices.length && !preservesWaypoints(route, vertices))
          return fallback.call(this, vertices, options, edgeView);
        return route;
      } finally {
        edgeView.__aspenRouteFallback = usedFallback;
        edgeView.graph?.trigger('aspen:route-status', { edge: edgeView.cell });
      }
    };
  }
  return drawing;
}

// X6 updates incident edges on node movement, but unrelated routes can keep
// crossing the moved obstacle until the drawing is reloaded. Recompute views
// after the drag ends without changing the user's saved vertices.
function refreshAfterNodeMove(graph) {
  for (const edge of graph.getEdges()) {
    if (edge.getData()?.entityKind !== 'stream') continue;
    boundaryOrientation.syncBoundarySymbols(graph, edge);
    const view = graph.findViewByCell(edge);
    if (view) view.update();
  }
}

module.exports = { installAdaptiveFallback, preservesWaypoints, refreshAfterNodeMove };
