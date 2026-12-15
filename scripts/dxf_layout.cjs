/* 与浏览器共用布局器，确保 DXF 使用保存版本的节点坐标。 */
const { layoutDiagram } = require('../src/cljs/aspen_to_pid/frontend/diagram.js');
const controls = require('../src/cljs/aspen_to_pid/frontend/pfd-control-layer.js');
const equipmentAnchor = require('../src/cljs/aspen_to_pid/frontend/equipment-control-anchor.js');
let input = '';
process.stdin.setEncoding('utf8');
process.stdin.on('data', chunk => { input += chunk; });
process.stdin.on('end', async () => {
  try {
    const request = JSON.parse(input);
    const s = request.snapshot || request;
    if (request.diagram_kind === 'pid') {
      const {layoutPid,pfdToPidScale} = require('../src/cljs/aspen_to_pid/frontend/pid_diagram.js');
      const graph = await layoutPid(s.case, s.symbols, s.mapping, s.positions, s.pid_routes || s.routes, s.pid, null,
        {avoidCandidateBoxes: true, usePortMidpoint: true, inlineAnchors: true, labelOffsets: s.label_offsets || {}, annotations: s.annotations || []});
      const {schematic} = require('../src/cljs/aspen_to_pid/frontend/pump-station.js');
      const pumpStations = (s.pid?.pump_stations || []).map(station => schematic(s.case, station));
      process.stdout.write(JSON.stringify({...graph, pump_stations:pumpStations, cad_pid_scale:pfdToPidScale}));
      return;
    }
    const graph = await layoutDiagram(s.case, s.symbols, s.mapping, s.positions, s.routes);
    const items = (s.pid?.items || []).filter(item => !item.stream_id?.startsWith('utility:') && (item.pfd_anchor || item.equipment_anchor) && item.status !== 'rejected');
    const ids = new Set(items.map(item => item.id));
    const signals = (s.pid?.signals || []).filter(signal => signal.state === 'draft' && ids.has(signal.source_id) && ids.has(signal.target_id));
    const {tripValves} = require('../src/cljs/aspen_to_pid/frontend/distillation-interlocks.js');
    const targets = new Set([...tripValves(s.pid),...signals.map(signal => signal.target_id)]);
    graph.controls = items.map(item => {
      const symbol = controls.findSymbol(item.symbol);
      if (item.symbol && !symbol) throw Error('unknown control symbol');
      const node = controls.controlNode(item, targets.has(item.id));
      const equipment = item.equipment_anchor && graph.nodes.find(n=>n.id===`unit:${item.equipment_anchor.unit_id}`);
      const equipmentPlacement = equipment && equipmentAnchor.placement(equipment,item.equipment_anchor);
      if (item.equipment_anchor && !equipmentPlacement) throw Error('equipment instrument outline unavailable');
      return {...item, glyph: item.kind === 'valve' ? controls.valveGlyph(false, symbol) : (symbol ? controls.instrumentGlyph(symbol) : null),
        ...(equipmentPlacement ? {equipment_placement:equipmentPlacement} : {}), actuator: node.attrs.actuator.d};
    });
    graph.signals = signals;
    process.stdout.write(JSON.stringify(graph));
  } catch (_) {
    process.stderr.write('layout failed');
    process.exitCode = 1;
  }
});
