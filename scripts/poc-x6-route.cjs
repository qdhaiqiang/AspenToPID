/* EXPERIMENT ONLY: compare X6 routed intermediate points outside a browser.
 * This fake DOM and node-view model do not reproduce connection-point clipping,
 * are not a security sandbox, and must not be used for DXF or untrusted input. */
const fs = require('fs');
const vm = require('vm');
const path = require('path');

function loadX6() {
  const mod = { exports: {} };
  const dummy = new Proxy(function () { return dummy; }, {
    get(_target, key) { if (key === 'style') return {}; if (key === Symbol.toPrimitive) return () => ''; return dummy; },
    apply() { return dummy; }, construct() { return dummy; }
  });
  const document = { documentElement: { style: {} }, createElement: () => dummy,
    createElementNS: () => dummy, addEventListener() {} };
  const file = path.join(__dirname, '../node_modules/@antv/x6/dist/x6.min.js');
  vm.runInNewContext(fs.readFileSync(file, 'utf8'), {
    module: mod, exports: mod.exports, require, console, window: { document, navigator: { userAgent: '' } },
    self: {}, navigator: { userAgent: '' }, document, setTimeout, clearTimeout
  });
  return mod.exports;
}

function probe(graph) {
  const { Rectangle, routerPresets } = loadX6();
  const nodes = new Map(graph.nodes.map(n => [n.id, { ...n,
    getBBox() { return new Rectangle(n.x, n.y, n.width, n.height); },
    isVisible() { return true; }, getAncestors() { return []; } }]));
  const model = { on() {}, getCell(id) { return nodes.get(id); }, getNodes() { return [...nodes.values()]; } };
  const bbox = terminal => {
    const n = nodes.get(terminal.cell);
    if (!terminal.port) return new Rectangle(n.x, n.y, n.width, n.height);
    const p = n.data.portPositions.find(port => port.id === terminal.port);
    return new Rectangle(n.x + p.x - 3, n.y + p.y - 3, 6, 6);
  };
  return graph.edges.map(e => {
    const sourceBBox = bbox(e.source), targetBBox = bbox(e.target);
    const edge = { source: e.source, target: e.target,
      getSourceCellId() { return e.source.cell; }, getTargetCellId() { return e.target.cell; } };
    const view = { sourceBBox, targetBBox, sourceAnchor: sourceBBox.getCenter(), targetAnchor: targetBBox.getCenter(),
      cell: edge, graph: { model, grid: { getGridSize() { return 10; } } } };
    const options = { ...e.router.args };
    options.fallbackRouter = function (vertices, opts, edgeView) {
      if (vertices.length) return routerPresets.orth.call(this, vertices, opts, edgeView);
      const retry = { ...opts, padding: 5, fallbackRouter: routerPresets.orth };
      delete retry.previousDirectionAngle;
      return routerPresets.manhattan.call(this, vertices, retry, edgeView);
    };
    const result = routerPresets.manhattan.call(view, e.vertices || [], options, view);
    return { id: e.id, route: result.map(p => ({ x: p.x, y: p.y })) };
  });
}
// Limited to this experiment's default port circles and rectangular boundaries.
// Fails closed on other node kinds, coincident reference points, or invalid sizes.
function probeCenterlines(graph) {
  const routes = new Map(probe(graph).map(r => [r.id, r.route]));
  const nodes = new Map(graph.nodes.map(n => [n.id, n]));
  function anchor(terminal) {
    const n = nodes.get(terminal.cell);
    if (!n || !Number.isFinite(n.x) || !Number.isFinite(n.y) || !(n.width > 0 && n.height > 0)) throw Error('unsupported node');
    if (terminal.port) {
      const style = n.data.probeStyle;
      if (style?.shape !== 'circle' || style.radius !== 3 || style.strokeOffset !== 0) throw Error('unsupported port style');
      const p = n.data.portPositions.find(q => q.id === terminal.port);
      if (!p || !Number.isFinite(p.x) || !Number.isFinite(p.y)) throw Error('unsupported port');
      return { x: n.x + p.x, y: n.y + p.y };
    }
    if (n.data.entityKind !== 'boundary' || n.shape !== 'rect' || n.data.probeStyle?.shape !== 'rect' || n.data.probeStyle.strokeOffset !== 1) throw Error('unsupported boundary');
    return { x: n.x + n.width / 2, y: n.y + n.height / 2 };
  }
  function clip(terminal, center, towards) {
    const dx = towards.x - center.x, dy = towards.y - center.y, length = Math.hypot(dx, dy);
    if (!(length > 0)) throw Error('coincident route');
    const n = nodes.get(terminal.cell);
    let distance = 3;
    if (!terminal.port) {
      const tx = dx === 0 ? Infinity : n.width / 2 / Math.abs(dx);
      const ty = dy === 0 ? Infinity : n.height / 2 / Math.abs(dy);
      distance = Math.min(tx, ty) * length + 1; // default boundary stroke width 2
    }
    return { x: center.x + dx * distance / length, y: center.y + dy * distance / length };
  }
  return graph.edges.map(e => {
    const route = routes.get(e.id), source = anchor(e.source), target = anchor(e.target);
    const forward = [...route, target].find(p => p.x !== source.x || p.y !== source.y);
    const backward = [...route].reverse().concat([source]).find(p => p.x !== target.x || p.y !== target.y);
    if (!forward || !backward) throw Error('coincident route');
    return { id: e.id, sourcePoint: clip(e.source, source, forward), route,
      targetPoint: clip(e.target, target, backward) };
  });
}
module.exports = { probe, probeCenterlines };
if (require.main === module) {
  let input = ''; process.stdin.setEncoding('utf8');
  process.stdin.on('data', chunk => { input += chunk; });
  process.stdin.on('end', () => process.stdout.write(JSON.stringify(probe(JSON.parse(input)))));
}
