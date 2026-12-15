/* 从已校验的工艺模型构建 ELK 布局和 X6 图形，保留每条物流及端口身份。 */
const ELK = require('elkjs/lib/elk.bundled.js');
const orientation = require('./boundary-orientation.js');
const unitSymbolSelection = require('./unit-symbols.js');
const engineeringSymbols = require('./pfd-symbols.js');
const { portGeometryV1 } = require('./pfd-port-geometry-v1.js');
const { symbolPresentationV2, strokedPathV2, filledPathV2 } = require('./pfd-symbol-renderer-v2.js');
const { specLabelText } = require('./spec-label.js');
const { validCustomerVectorSnapshot, customerVectorPrimitives, customerVectorLeads } = require('./customer-vector.js');
const supportedEngineeringShapes = new Set(['pfd-column','pfd-column-tall','pfd-column-profile','pfd-exchanger','pfd-pump','pfd-vessel',
  'pfd-exchanger-vertical','pfd-vessel-horizontal','pfd-pump-generic']);

function validGeometrySnapshot(shape, snapshot) {
  if (!supportedEngineeringShapes.has(shape) || !snapshot || snapshot.schema_version !== 'pfd-symbol-v1' || snapshot.shape !== shape ||
      Object.keys(snapshot).sort().join(',') !== 'definition,schema_version,shape') return false;
  const d = snapshot.definition, allowed = new Set(['label','height','left','right','paths','portMinY','portMaxY','internalLabel','noteY','noteFontSize','filled']);
  if (!d || typeof d !== 'object' || Array.isArray(d) || Object.keys(d).some(k => !allowed.has(k)) ||
      typeof d.label !== 'string' || !d.label.trim() || d.label.length > 200) return false;
  const height = d.height ?? 200, bounded = (v, lo, hi) => Number.isFinite(v) && v >= lo && v <= hi;
  if (!bounded(height, 40, 1000) || !bounded(d.left, 0, 144) || !bounded(d.right, d.left, 144) ||
      !bounded(d.portMinY, 0, height) || !bounded(d.portMaxY, d.portMinY, height) ||
      (d.internalLabel != null && (typeof d.internalLabel !== 'string' || d.internalLabel.length > 200)) ||
      (d.noteY != null && !bounded(d.noteY, 0, height)) || (d.noteFontSize != null && !bounded(d.noteFontSize, 1, 100))) return false;
  if (!(Array.isArray(d.paths) && d.paths.length > 0 && d.paths.length <= 50 && d.paths.every(path =>
    Array.isArray(path) && path.length >= 2 && path.length <= 200 && path.every(point =>
      Array.isArray(point) && point.length === 2 && bounded(point[0], 0, 144) && bounded(point[1], 0, height))))) return false;
  return d.filled == null || (Array.isArray(d.filled) && new Set(d.filled).size === d.filled.length &&
    d.filled.every(i => Number.isInteger(i) && i >= 0 && i < d.paths.length));
}

function freezeSymbolGeometry(shape) {
  const definition = engineeringSymbols[shape];
  if (!definition) return null;
  return { schema_version: 'pfd-symbol-v1', shape, definition: JSON.parse(JSON.stringify(definition)) };
}

function geometryForSymbol(symbol) {
  if (symbol?.geometry_snapshot) {
    if (!validGeometrySnapshot(symbol.shape, symbol.geometry_snapshot)) throw new Error(`图例 ${symbol.id} 的固定几何无效`);
    return symbol.geometry_snapshot.definition;
  }
  return engineeringSymbols[symbol?.shape] || null;
}

const unitId = id => `unit:${id}`;
const boundaryId = (side, id) => `boundary:${side}:${id}`;
const portId = (unit, port) => `port:${unit}:${port}`;
const edgeId = id => `stream:${id}`;

// 图外连接符的边界中心落在物流线上，名称放在符号上方。
function boundaryPresentation(stream, side, left = false) {
  const wrap = value => { const chars=Array.from(value), lines=[];
    for(let i=0;i<chars.length;i+=10) lines.push(chars.slice(i,i+10).join(''));
    return lines;
  };
  const lines=wrap(stream.boundary?.material || stream.name);
  const location=wrap(stream.boundary?.location || (side === 'from' ? '输入 · 来源待定' : '输出 · 去向待定'));
  const locationHeight=location.length*12, half=Math.max(39,locationHeight+lines.length*12+10);
  const width=160, height=half*2, mid=half, top=mid-locationHeight-5;
  return {width,height,label:[...lines,...location].join('\n'),
    shape:'rect',markup:[{tagName:'rect',selector:'body'},{tagName:'path',selector:'symbol'},
      {tagName:'text',selector:'material'},{tagName:'text',selector:'destination'},{tagName:'text',selector:'scope'}],
    attrs:{body:{fill:'transparent',stroke:'transparent'},
      symbol:{d:orientation.path(top, mid, left),fill:'white',stroke:'#38556b',strokeWidth:1.4},
      material:{text:lines.join('\n'),fill:'#173b57',fontSize:12,refX:'50%',refY:top-8-(lines.length-1)*6,textAnchor:'middle',textVerticalAnchor:'middle'},
      destination:{text:location.join('\n'),fill:'#38556b',fontSize:11,refX:left ? 85 : 75,refY:mid-locationHeight/2,textAnchor:'middle',textVerticalAnchor:'middle'},
      scope:{text:stream.boundary?.area || '界区待定',fill:'#38556b',fontSize:11,refX:left ? 85 : 75,refY:mid+8,textAnchor:'middle',textVerticalAnchor:'middle'}}};
}

// 编号附着在路线中点，短引线的末端落在物流线上。
function streamNumberLabel(tag, distance = 0.5) {
  const width = Math.max(34, Array.from(tag).length * 8 + 12);
  return {position:{distance,offset:0,options:{keepGradient:true,ensureLegibility:true}},
    markup:[{tagName:'line',selector:'leader'},{tagName:'rect',selector:'body'},{tagName:'text',selector:'label'}],
    attrs:{rect:{ref:null,refWidth:null,refHeight:null},leader:{x1:0,y1:0,x2:0,y2:-8,stroke:'#38556b',strokeWidth:1.2},
      body:{x:-width/2,y:-25,width,height:17,rx:0,ry:0,fill:'#fff',stroke:'#38556b',strokeWidth:1.2},
      label:{x:0,y:-16.5,text:tag,fill:'#173b57',fontSize:11,textAnchor:'middle',textVerticalAnchor:'middle'}}};
}

// 未记录任何工况时不在每根线旁重复三项“待定”；属性和表格仍保留缺失状态。
function streamLabel(stream, engineering) {
  const name = stream.name;
  if (!engineering || [stream.temperature_k,stream.pressure_pa_abs,stream.mass_flow_kg_h].every(v=>v == null)) return name;
  const conditions = [[stream.temperature_k,'T','K'], [stream.pressure_pa_abs,'P','Pa'], [stream.mass_flow_kg_h,'F','kg/h']]
    .filter(([value])=>value != null)
    .map(([value,variable,unit])=>variable+': '+formatProcessValue(value)+' '+unit);
  return [name,conditions.join('  ')].join('\n');
}

function dataLabelPosition(data,symbols,mapping,stream,labelOffsets) {
  if (labelOffsets[edgeId(stream.id)]) { const {distance, offset} = labelOffsets[edgeId(stream.id)]; return {distance, offset}; }
  const position = defaultLabelPosition(data,symbols,mapping,stream.id);
  if (!stream.tag || Math.abs(position.offset) >= 55) return position;
  return {...position,offset:position.offset > 0 ? 55 : -55};
}

// 已保存的坐标及演示模板坐标不能被自动避让移动。
function placeUnpinned(children, initial, pinned, gap = 30) {
  const boxes = [];
  const overlap = (a, b) => a.x < b.x + b.width + gap && a.x + a.width + gap > b.x &&
    a.y < b.y + b.height + gap && a.y + a.height + gap > b.y;
  const ordered = [...children.filter(n => pinned.has(n.id)), ...children.filter(n => !pinned.has(n.id))];
  const result = new Map();
  for (const node of ordered) {
    const base = initial.get(node.id), box = { ...base, width: node.width, height: node.height };
    if (!pinned.has(node.id) && boxes.some(other => overlap(box, other))) {
      let chosen = null;
      for (let ring = 1; ring <= 80 && !chosen; ring++) {
        const step = 64;
        const candidates = [];
        for (let dx = -ring; dx <= ring; dx++) for (let dy = -ring; dy <= ring; dy++) {
          if (Math.max(Math.abs(dx), Math.abs(dy)) === ring) candidates.push({dx,dy});
        }
        candidates.sort((a,b) => (Math.abs(a.dx)+Math.abs(a.dy)) - (Math.abs(b.dx)+Math.abs(b.dy)) || a.dy-b.dy || a.dx-b.dx);
        for (const {dx,dy} of candidates) {
          const candidate = {...box, x:base.x+dx*step, y:base.y+dy*step};
          if (!boxes.some(other => overlap(candidate,other))) { chosen=candidate; break; }
        }
      }
      if (chosen) Object.assign(box, chosen);
    }
    boxes.push(box); result.set(node.id, {x:box.x,y:box.y});
  }
  return result;
}

// 专用于合成演示案例的图面位置，不根据名称推断用户工艺；已保存的位置优先。
const continuousReferencePositions = {
  'unit:column-01': { x: 500, y: 360 },
  'unit:condenser-01': { x: 500, y: 80 },
  'unit:reflux-drum-01': { x: 940, y: 100 },
  'unit:reflux-pump-01': { x: 940, y: 390 },
  'unit:reboiler-01': { x: 220, y: 690 },
  'boundary:in:feed': { x: 180, y: 571 },
  'boundary:out:distillate': { x: 1250, y: 174 },
  'boundary:out:bottoms': { x: 1040, y: 925 }
};
// 历史图纸可能只保存了部分位置；旧图例继续使用旧版示例位置。
const continuousDemoPositions = {
  'unit:column-01': { x: 400, y: 180 },
  'unit:condenser-01': { x: 720, y: 65 },
  'unit:reflux-drum-01': { x: 1040, y: 65 },
  'unit:reflux-pump-01': { x: 1040, y: 360 },
  'unit:reboiler-01': { x: 720, y: 550 },
  'boundary:in:feed': { x: 100, y: 389 },
  'boundary:out:distillate': { x: 1420, y: 99 },
  'boundary:out:bottoms': { x: 1150, y: 624 }
};

function buildTopology(data, unitSymbols = new Map()) {
  const nodes = data.units.map(unit => ({
    id: unitId(unit.id), width: 144, height: geometryForSymbol(unitSymbols.get(unit.id))?.height || (geometryForSymbol(unitSymbols.get(unit.id)) ? 200 : 74),
    layoutOptions: { 'elk.portConstraints': 'FIXED_ORDER' },
    ports: unit.ports.map(p => ({
      id: portId(unit.id, p.id), width: 6, height: 6,
      layoutOptions: { 'elk.port.side': ({ left: 'WEST', right: 'EAST', top: 'NORTH', bottom: 'SOUTH' })[p.side] || (p.direction === 'in' ? 'WEST' : 'EAST') }
    }))
  }));
  const edges = [];
  for (const stream of data.streams) {
    if (!stream.from) { const {width,height} = boundaryPresentation(stream, 'from'); nodes.push({ id: boundaryId('in', stream.id), width, height }); }
    if (!stream.to) { const {width,height} = boundaryPresentation(stream, 'to'); nodes.push({ id: boundaryId('out', stream.id), width, height }); }
    edges.push({
      id: edgeId(stream.id),
      sources: [stream.from ? portId(stream.from.unit_id, stream.from.port_id) : boundaryId('in', stream.id)],
      targets: [stream.to ? portId(stream.to.unit_id, stream.to.port_id) : boundaryId('out', stream.id)]
    });
  }
  return { id: 'flowsheet', layoutOptions: {
    'elk.algorithm': 'layered', 'elk.direction': 'RIGHT', 'elk.edgeRouting': 'ORTHOGONAL',
    'elk.spacing.nodeNode': '55', 'elk.layered.spacing.nodeNodeBetweenLayers': '300'
  }, children: nodes, edges };
}

// 图面显示保留八位有效数字；原始数值仍保留在模型及表格中。
function formatProcessValue(value) {
  return value == null ? '待定' : Number(value.toPrecision(8)).toString();
}

// Generic box labels should stay inside the box even when it has a bottom port.
// This estimate is only a fit aid; long labels still require visual review.
function genericLabelFont(unit) {
  const widths=[unit.tag,unit.name].filter(Boolean).map(line=>Array.from(line).reduce((n,ch)=>n+(ch.codePointAt(0)<128 ? 0.7 : 1),0));
  return Math.min(14,Math.max(10,Math.floor(124/Math.max(1,...widths))));
}

function defaultLabelPosition(data, symbols, mapping, streamId) {
  const demo = data.case_id === 'continuous-methanol-water-demo' && data.provenance?.origin === 'synthetic';
  const newReference = demo && symbols.find(s => s.id === mapping['heat-exchanger'])?.shape === 'pfd-exchanger-vertical' &&
    symbols.find(s => s.id === mapping.vessel)?.shape === 'pfd-vessel-horizontal' && symbols.find(s => s.id === mapping.pump)?.shape === 'pfd-pump-generic';
  const referenceLabels = { overhead: {distance:0.5,offset:-125}, 'bottom-draw': {distance:0.35,offset:-50},
    boilup: {distance:0.5,offset:-42}, bottoms: {distance:0.5,offset:40} };
  if (newReference && referenceLabels[streamId]) return referenceLabels[streamId];
  const engineering = data.units.some(unit => geometryForSymbol(unitSymbolSelection.symbolFor(data, unit, symbols, mapping)));
  return { distance: demo && streamId === 'bottom-draw' ? 0.62 : 0.5,
    offset: !engineering ? 0 : demo && streamId === 'reflux-in' ? -105 : demo && streamId === 'bottom-draw' ? -50 : demo && ['reflux', 'boilup'].includes(streamId) ? 35 : -32 };
}

async function layoutDiagram(data, symbols, mapping, positions = {}, routes = {}, labelOffsets = {}) {
  const unitSymbols = new Map();
  for (const unit of data.units) {
    // 类型未映射图例时用虚线占位符保持图面可见，不得冒充其他设备图例；保存时服务端仍要求映射。
    const symbol = unitSymbolSelection.symbolFor(data, unit, symbols, mapping) ||
      { id: `missing:${unit.type}`, kind: unit.type, name: '图例待补充', shape: 'rect', color: '#fdf3e3', missing: true };
    if ((!['rect', 'ellipse', 'path', 'customer-vector', ...Object.keys(engineeringSymbols)].includes(symbol.shape) && !validGeometrySnapshot(symbol.shape, symbol.geometry_snapshot)) || !/^#[0-9a-f]{6}$/i.test(symbol.color)) {
      throw new Error(`图例 ${symbol.id} 的形状或颜色无效`);
    }
    if (symbol.shape === 'path' && (typeof symbol.path !== 'string' || symbol.path.length > 2000 || !/^[MmLlHhVvCcSsQqTtAaZz0-9eE.,+\s-]+$/.test(symbol.path))) {
      throw new Error(`图例 ${symbol.id} 的矢量路径无效`);
    }
    if (symbol.shape === 'customer-vector' && !validCustomerVectorSnapshot(symbol.vector_snapshot)) {
      throw new Error(`图例 ${symbol.id} 的客户矢量数据无效`);
    }
    geometryForSymbol(symbol);
    unitSymbols.set(unit.id, symbol);
  }
  const layout = await new ELK().layout(buildTopology(data, unitSymbols));
  const demo = data.case_id === 'continuous-methanol-water-demo' && data.provenance?.origin === 'synthetic';
  const referenceDemo = demo && unitSymbols.get('condenser-01')?.shape === 'pfd-exchanger-vertical' &&
    unitSymbols.get('reflux-drum-01')?.shape === 'pfd-vessel-horizontal' && unitSymbols.get('reflux-pump-01')?.shape === 'pfd-pump-generic';
  const demoPositions = referenceDemo ? continuousReferencePositions : continuousDemoPositions;
  const coords = placeUnpinned(layout.children,
    new Map(layout.children.map(n => [n.id, positions[n.id] || (demo && demoPositions[n.id]) || { x: n.x + 30, y: n.y + 30 }])),
    new Set(layout.children.filter(n => positions[n.id] || (demo && demoPositions[n.id])).map(n => n.id)));
  // Only an explicit boilup return identifies a reboiler candidate. Preserve every saved position.
  // ELK treats cycles as ordinary edges and can otherwise put this exchanger above the tower.
  if (!demo) {
    const units = new Map(data.units.map(unit => [unit.id, unit]));
    const hasSavedRoute = id => data.streams.some(item =>
      (item.from?.unit_id === id || item.to?.unit_id === id) && Array.isArray(routes[edgeId(item.id)]));
    const returns = data.streams.filter(stream => stream.from && stream.to &&
      stream.to.port_id === 'boilup' && units.get(stream.to.unit_id)?.type === 'distillation-column' &&
      units.get(stream.from.unit_id)?.type === 'heat-exchanger');
    for (const stream of returns) {
      const reboilerId = unitId(stream.from.unit_id), columnId = unitId(stream.to.unit_id);
      if (positions[reboilerId] || hasSavedRoute(stream.from.unit_id) ||
          returns.filter(item => item.from.unit_id === stream.from.unit_id).length !== 1) continue;
      const column = layout.children.find(node => node.id === columnId);
      const reboiler = layout.children.find(node => node.id === reboilerId);
      const anchor = coords.get(columnId);
      if (!column || !reboiler || !anchor) continue;
      const occupied = layout.children.filter(node => node.id !== reboilerId).map(node => ({...coords.get(node.id), width:node.width, height:node.height}));
      const returnPort = units.get(stream.to.unit_id)?.ports?.find(port => port.id === stream.to.port_id);
      for (let i=0;i<20;i++) {
        const x = returnPort?.side === 'left' ? anchor.x-reboiler.width-120-i*80 : anchor.x+column.width+120+i*80;
        const candidate = {x, y:anchor.y+column.height+80,
          width:reboiler.width, height:reboiler.height};
        const clear = occupied.every(box => candidate.x >= box.x+box.width+30 || box.x >= candidate.x+candidate.width+30 ||
          candidate.y >= box.y+box.height+30 || box.y >= candidate.y+candidate.height+30);
        if (clear) { coords.set(reboilerId,{x:candidate.x,y:candidate.y}); break; }
      }
      // When the declared bottoms outlet goes directly to a cooler, keeping that
      // cooler in the same lower band avoids a full-height return across the sheet.
      const bottoms = data.streams.filter(item => item.from?.unit_id === stream.from.unit_id &&
        item.from.port_id === 'bottoms' && units.get(item.to?.unit_id)?.type === 'heat-exchanger');
      if (bottoms.length !== 1) continue;
      const coolerId = unitId(bottoms[0].to.unit_id), cooler = layout.children.find(node => node.id === coolerId);
      const reboilerPosition = coords.get(reboilerId);
      if (!cooler || !reboilerPosition || positions[coolerId] || hasSavedRoute(bottoms[0].to.unit_id) || coolerId === reboilerId) continue;
      const otherBoxes = layout.children.filter(node => node.id !== coolerId)
        .map(node => ({...coords.get(node.id), width:node.width, height:node.height}));
      for (let i=0;i<20;i++) {
        const candidate = {x:reboilerPosition.x+reboiler.width+160+i*80, y:reboilerPosition.y,
          width:cooler.width, height:cooler.height};
        const clear = otherBoxes.every(box => candidate.x >= box.x+box.width+30 || box.x >= candidate.x+candidate.width+30 ||
          candidate.y >= box.y+box.height+30 || box.y >= candidate.y+candidate.height+30);
        if (clear) { coords.set(coolerId,{x:candidate.x,y:candidate.y}); break; }
      }
      const outputs = id=>data.streams.filter(s=>s.from?.unit_id===id);
      let outlets=outputs(bottoms[0].to.unit_id);
      if (outlets.length!==1) continue;
      let upstream=cooler;
      const transfer=units.get(outlets[0].to?.unit_id);
      if (transfer?.type==='pump') {
        const node=layout.children.find(n=>n.id===unitId(transfer.id));
        if (!node || positions[node.id] || hasSavedRoute(transfer.id)) continue;
        outlets=outputs(transfer.id);
        if (outlets.length!==1 || outlets[0].to) continue;
        const right=Math.max(...layout.children.filter(n=>n!==node).map(n=>coords.get(n.id).x+n.width));
        coords.set(node.id,{x:right+160,y:coords.get(coolerId).y+(cooler.height-node.height)/2});
        upstream=node;
      }
      if (outlets[0].to) continue;
      const boundaryId='boundary:out:'+outlets[0].id;
      const boundary=layout.children.find(n=>n.id===boundaryId), at=coords.get(upstream.id);
      if (!boundary || !at || positions[boundaryId] || routes[edgeId(outlets[0].id)]) continue;
      const rightEdge=Math.max(...layout.children.filter(n=>n!==boundary).map(n=>coords.get(n.id).x+n.width));
      coords.set(boundaryId,{x:rightEdge+160,y:at.y+(upstream.height-boundary.height)/2});
    }
  }
  const nodes = data.units.map(unit => {
    const symbol = unitSymbols.get(unit.id);
    const engineering = geometryForSymbol(symbol);
    const customPath = symbol.shape === 'path';
    const customerVector = symbol.shape === 'customer-vector';
    const vectorParts = customerVector ? customerVectorPrimitives(symbol.vector_snapshot) : [];
    const height = engineering ? (engineering.height || 200) : 74;
    const portPositions = engineering ? portGeometryV1(unit, engineering) : unit.ports.map(p => {
      const side = p.side || (p.direction === 'in' ? 'left' : 'right');
      const peers = unit.ports.filter(q => (q.side || (q.direction === 'in' ? 'left' : 'right')) === side);
      const offset = p.offset ?? ((peers.indexOf(p) + 1) / (peers.length + 1));
      return { id: portId(unit.id, p.id), side, x: side === 'left' ? 0 : side === 'right' ? 144 : 144 * offset,
        y: side === 'top' ? 0 : side === 'bottom' ? height : height * offset };
    });
    const vectorLeads = customerVector ? customerVectorLeads(symbol.vector_snapshot, portPositions) : '';
    const presentation = engineering ? symbolPresentationV2(unit, symbol, engineering, portPositions) : {
      shape: customPath || customerVector ? 'rect' : symbol.shape,
      label: [!unit.tag ? unit.name : `${unit.tag}\n${unit.name}`, specLabelText(unit)].filter(Boolean).join('\n'),
      ...(customPath || customerVector ? { markup: [{ tagName: 'rect', selector: 'body' }, ...(customPath ? [{ tagName: 'path', selector: 'symbol' }] : [{tagName:'path',selector:'vectorLeads'}, ...vectorParts.map((part, i) => ({tagName: part.tagName, selector: `vector${i}`}))]), { tagName: 'text', selector: 'label' }] } : {}),
      ...(symbol.missing ? { markup: [{ tagName: 'rect', selector: 'body' }, { tagName: 'text', selector: 'label' }, { tagName: 'text', selector: 'missingNote' }] } : {}),
      attrs: { body: { fill: symbol.color, stroke: symbol.missing ? '#b45309' : customerVector ? 'none' : '#2d5b7e', strokeWidth: 1.5, ...(symbol.missing ? { strokeDasharray: '5 3' } : {}) },
        ...(symbol.missing ? { missingNote: { text: '图例待补充', fill: '#b45309', fontSize: 10, refX: '50%', refY: '50%', y: 24, textAnchor: 'middle', textVerticalAnchor: 'middle' } } : {}),
        ...(customPath ? { symbol: { d: symbol.path, fill: 'none', stroke: symbol.color.toLowerCase() === '#ffffff' ? '#173b57' : symbol.color, strokeWidth: 1.6 } } : {}),
        ...(customerVector ? { vectorLeads: { d: vectorLeads, fill:'none', stroke:'#72879a', strokeWidth:1.2, strokeDasharray:'3 2', pointerEvents:'none' } } : {}),
        ...Object.fromEntries(vectorParts.map((part, i) => [`vector${i}`, part.attrs])),
        label: { fill: '#173b57', fontSize: genericLabelFont(unit),
          refX: customerVector && portPositions.some(p => p.side === 'bottom') ? '100%' : '50%',
          refY: customerVector ? '100%' : '50%',
          ...(customerVector ? { y: 12, ...(portPositions.some(p => p.side === 'bottom') ? { x: 8 } : {}) } : {}),
          textAnchor: customerVector && portPositions.some(p => p.side === 'bottom') ? 'start' : 'middle', textVerticalAnchor: 'middle' } },
      ports: { groups: { engineering: { position: 'absolute', attrs: { circle: { r: 3, magnet: false, stroke: '#456b8d', fill: '#fff' } } } }, items: portPositions.map(p => ({ id: p.id, group: 'engineering', args: { x: p.x, y: p.y } })) }
    };
    return {
      id: unitId(unit.id), ...coords.get(unitId(unit.id)), width: 144, height, ...presentation,
      data: { entityKind: 'unit', entityId: unit.id, unitType: unit.type, tag: unit.tag || null, symbolId: symbol.id, name: unit.name, engineeringShape: engineering ? symbol.shape : null, ...(engineering ? { engineeringGeometry: engineering } : {}), ...(symbol.missing ? { missingSymbol: true } : {}), portPositions }
    };
  });
  for (const stream of data.streams) for (const side of ['from', 'to']) {
    if (stream[side]) continue;
    const id = boundaryId(side === 'from' ? 'in' : 'out', stream.id);
    const peer = stream[side === 'from' ? 'to' : 'from'];
    const ownPos = coords.get(id), peerPos = coords.get(unitId(peer.unit_id));
    const left = orientation.pointsLeft({...ownPos, width:160}, {...peerPos, width:144}, side === 'from');
    const {label: _label, ...presentation} = boundaryPresentation(stream, side, left);
    const mid = presentation.height / 2;
    const location = stream.boundary?.location || (side === 'from' ? '输入 · 来源待定' : '输出 · 去向待定');
    const top = mid - Math.ceil(Array.from(location).length / 10) * 12 - 5;
    nodes.push({ id, ...coords.get(id), ...presentation, label: _label,
      data: { entityKind: 'boundary', entityId: stream.id, boundaryTop:top, boundaryMid:mid }
    });
  }
  const engineeringDrawing = [...unitSymbols.values()].some(s => geometryForSymbol(s));
  // New drawings choose the convention explicitly. The narrow historical
  // fallback preserves already-saved RevM snapshots that predate this field.
  const legacyReferenceGap = data.provenance?.source_reference === 'sha256:70e660a6398b56d5f035f0ad50c4f993fc2c45bdd1e6ffb7031ef9b36a29d484' &&
    typeof data.engineering_basis?.layout_constraints === 'string' &&
    data.engineering_basis.layout_constraints.includes('L-011：两条不相连管线几何交叉时严格复用模板/PFD.dwg的断线让行表达');
  const crossingStyle = data.drawing_rules?.crossing_style;
  const referenceGap = crossingStyle === 'gap' || (crossingStyle == null && legacyReferenceGap);
  const nodeById = new Map(nodes.map(n => [n.id, n]));
  const endpointSide = (endpoint, fallback) => {
    const node = nodeById.get(endpoint.cell);
    return node?.data?.portPositions?.find(p => p.id === endpoint.port)?.side || fallback;
  };
  const edges = data.streams.map(stream => ({
    id: edgeId(stream.id),
    source: stream.from ? { cell: unitId(stream.from.unit_id), port: portId(stream.from.unit_id, stream.from.port_id) }
                        : { cell: boundaryId('in', stream.id) },
    target: stream.to ? { cell: unitId(stream.to.unit_id), port: portId(stream.to.unit_id, stream.to.port_id) }
                      : { cell: boundaryId('out', stream.id) },
    data: { entityKind: 'stream', entityId: stream.id, name: stream.name, tag: stream.tag || null },
    labels: [{ position: dataLabelPosition(data, symbols, mapping, stream, labelOffsets), attrs: { label: { text: streamLabel(stream, engineeringDrawing), fill: '#24445c', fontSize: 12 }, ...(engineeringDrawing ? { body: { fill: '#fff', fillOpacity: 0.92, stroke: 'none' } } : {}) } }, ...(stream.tag ? [streamNumberLabel(stream.tag, labelOffsets[edgeId(stream.id)]?.badge_distance ?? 0.5)] : [])],
    ...(routes[edgeId(stream.id)] ? { vertices: routes[edgeId(stream.id)] } : {}),
    router: Array.isArray(routes[edgeId(stream.id)]) && data.drawing_rules?.cad_route_streams?.includes(stream.id)
      ? { name: 'normal' } : engineeringDrawing ? { name: 'manhattan', args: { maxLoopCount: 15000, padding: 18,
      startDirections: [stream.from ? endpointSide({cell: unitId(stream.from.unit_id), port: portId(stream.from.unit_id, stream.from.port_id)}, 'right') : 'right'],
      endDirections: [stream.to ? endpointSide({cell: unitId(stream.to.unit_id), port: portId(stream.to.unit_id, stream.to.port_id)}, 'left') : 'left'] } } : { name: 'manhattan', args: { maxLoopCount: 15000, padding: 18 } },
    connector: { name: 'jumpover', args: { size: 6, ...(referenceGap ? { type: 'gap' } : {}) } },
    attrs: { line: { stroke: '#334c65', strokeWidth: 1.8 } }
  }));
  return { nodes, edges };
}

function engineeringSymbolViewBox(shape, snapshot) {
  const symbol = geometryForSymbol({shape, geometry_snapshot: snapshot});
  return symbol ? `0 0 144 ${symbol.height || 200}` : null;
}

function engineeringSymbolPath(shape, snapshot) {
  const symbol = geometryForSymbol({shape, geometry_snapshot: snapshot});
  return symbol ? strokedPathV2(symbol) : null;
}

function engineeringSymbolFilledPath(shape, snapshot) {
  const symbol = geometryForSymbol({shape, geometry_snapshot: snapshot});
  return symbol ? (filledPathV2(symbol) || null) : null;
}
module.exports = { buildTopology, layoutDiagram, engineeringSymbolPath, engineeringSymbolFilledPath, engineeringSymbolViewBox, defaultLabelPosition, placeUnpinned, freezeSymbolGeometry, validGeometrySnapshot, validCustomerVectorSnapshot, customerVectorPrimitives };
