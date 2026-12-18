/* 将当前 X6 画布真实渲染几何送至服务端布局检查；结果不等于工程审核。 */
const {outlinePoint}=require('./equipment-control-anchor.js');
// Only edit previews need candidate taps. Keep them out of saved drawing geometry.
function measuredTaps(node){
  const result=[];
  for(const side of ['right','left','top','bottom']){
    for(const fraction of [.12,.88,.3,.7,.5]){
      const p=outlinePoint(node,{side,fraction});
      if(p)result.push({side,fraction,x:p.x,y:p.y});
    }
  }
  return result;
}
const kinds = { 'distillation-column': 'column', 'heat-exchanger': 'exchanger', pump: 'pump', vessel: 'vessel' };
const descriptions = {
  BOX_OVERLAP: '设备或边界重叠', BOX_TOUCH: '设备间距不足', LABEL_LABEL: '文字重叠',
  LABEL_BOX: '文字与设备重叠', LABEL_LINE: '文字与管线重叠', LINE_THROUGH_BOX: '管线穿过设备',
  ANNOTATION_NODE_CONTACT: '自由线条进入对象包围框', ANNOTATION_PIPE_CONTACT: '自由线条与物流接触',
  ANNOTATION_ANNOTATION_CONTACT: '自由线条相互接触', ANNOTATION_LABEL_CONTACT: '自由线条进入文字包围框',
  ANNOTATION_SELF_CONTACT: '自由线条自身接触',
  UNIT_NAME_PORT_LINE: '设备名称与端口引线重叠',
  UNIT_NAME_PORT_CHECK_INCOMPLETE: '设备名称与端口引线未完整检查',
  ANNOTATION_CHECK_INCOMPLETE: '自由线条检查未完成',
  JUNCTION_UNCONNECTED: '连接点没有显式连接物流', JUNCTION_MISSING_DIRECTION: '连接点缺少进入或流出物流',
  JUNCTION_UNRELATED_CROSSING: '连接点附近有未声明的交叉或重叠',
  JUNCTION_ENDPOINT_MISMATCH: '物流端点与声明的连接点不一致',
  JUNCTION_CHECK_INCOMPLETE: '连接点附近的检查未完成',
  PORT_LEAD_MISMATCH: '设备端口与图例引线不一致',
  CONTROL_OFF_PIPE: '阀门未落在关联管线上', CONTROL_LEAD_MISSING: '仪表引线缺失',
  CONTROL_LEAD_OFF_PIPE: '仪表测点未落在关联管线上', CONTROL_SIGNAL_INVALID: '控制关系端点或方向不完整',
  CONTROL_SIGNAL_COLLISION: '控制信号与其他图元相交或重叠', CONTROL_CHECK_INCOMPLETE: '控制信号检查未完成',
  PRODUCT_POSITION: '输出边界的位置需要核对', FEED_POSITION: '输入边界的位置需要核对',
  MERGE_WITHOUT_JUNCTION: '管线交汇处缺少明确连接点',
  CROSSING: '管线交叉', LINE_OVERLAP: '管线重叠', DANGLING_END: '管线端点未连接',
  MISSING_TAG: '缺少设备位号', MISSING_STREAM_ID: '缺少物流编号', UNCONNECTED_NODE: '设备未连接',
  MISSING_FOOTER: '图签缺少数据来源或审核状态', MISSING_TITLE: '缺少图名', TEXT_TOO_SMALL: '文字可能过小',
  LINE_DIAGONAL: '管线存在斜段', PORT_CROWDED: '端口过密', PORT_AMBIGUOUS: '端口连接不明确',
  WHITESPACE_POCKET: '图面空白较多', WHITESPACE_UNBALANCED: '图面内容分布不均',
  LINE_THROUGH_NODE_BOUNDS: '管线进入其他设备包围框',
  VESSEL_ORIENTATION: '塔体图面方向需要核对',
  FLOW_DIRECTION: '物流方向需要核对', NO_ARROWHEAD: '物流缺少箭头', UNLABELLED_STREAM: '物流缺少标注'
};
const guidance = {
  BOX_OVERLAP: '拖动相关设备或边界，留出间距后重新检查。',
  BOX_TOUCH: '适当拉开相关设备或边界的距离。',
  LABEL_LABEL: '选中相关物流，调整标注位置或移动设备。',
  LABEL_BOX: '调整物流标注位置，或移动相关设备。',
  LABEL_LINE: '选中相关物流后调整标注或管线折点。',
  LINE_THROUGH_BOX: '移动设备或调整相关物流的折点，避免管线穿过设备。',
  LINE_THROUGH_NODE_BOUNDS: '检查设备实际轮廓和管线；必要时移动设备或调整管线。',
  ANNOTATION_NODE_CONTACT: '核对自由线条与对象的实际轮廓及用途；该线条不代表工艺连接。',
  UNIT_NAME_PORT_LINE: '移动设备或调整图面，避免设备名称遮挡端口引线；核对名称归属。',
  UNIT_NAME_PORT_CHECK_INCOMPLETE: '拆分图页或减少图元后重新检查。',
  ANNOTATION_PIPE_CONTACT: '核对自由线条与物流的相交或重合；不得仅凭接触认定工艺连接。',
  ANNOTATION_ANNOTATION_CONTACT: '核对线条用途；相交或重合不代表工艺连接。',
  ANNOTATION_LABEL_CONTACT: '核对文字与线条是否遮挡；包围框接触可能是有意安排。',
  ANNOTATION_SELF_CONTACT: '核对线条是否有意交叉或重合；相交不代表工艺连接。',
  ANNOTATION_CHECK_INCOMPLETE: '拆分图页或简化线条后重新检查。',
  JUNCTION_UNCONNECTED: '根据明确工艺数据连接或删除该连接点，不得仅凭线路相交推断连接。',
  JUNCTION_MISSING_DIRECTION: '核对明确的入口、出口及工艺依据；数据不全时保持待定。',
  JUNCTION_UNRELATED_CROSSING: '调整线路并核对明确的端点关系，不得仅凭图面交叉认定连接。',
  JUNCTION_ENDPOINT_MISMATCH: '修正物流端点，并核对工艺连接与图面一致。',
  JUNCTION_CHECK_INCOMPLETE: '拆分图页或简化线路后重新检查；不能将结果视为布局通过。',
  PORT_LEAD_MISMATCH: '重新生成图例及端口后检查连接；再结合已确认的图例和工艺数据人工核对。',
  CONTROL_OFF_PIPE: '重新调整阀门位置和物流绑定。', CONTROL_LEAD_MISSING: '检查仪表及其测点引线。',
  CONTROL_LEAD_OFF_PIPE: '检查测点引线与关联物流的位置。', CONTROL_SIGNAL_INVALID: '检查信号关系的起点、终点及方向。',
  CONTROL_SIGNAL_COLLISION: '核对相关信号路径、测点引线、管线和文字位置。',
  CONTROL_CHECK_INCOMPLETE: '请分幅并重新检查控制线。',
  MISSING_TITLE: '请在图册中补充图名。', MISSING_FOOTER: '请核对图签中显示的数据来源和审核状态。',
  PRODUCT_POSITION: '核对输出边界和物流方向；项目图面规则可能有所不同。',
  FEED_POSITION: '核对输入边界和物流方向；项目图面规则可能有所不同。',
  MERGE_WITHOUT_JUNCTION: '核对端点，只有明确建立连接点才能表示连接。',
  CROSSING: '检查管线交叉是否必要；可调整设备位置或管线折点。',
  LINE_OVERLAP: '调整管线折点，避免不同物流重合。',
  LINE_DIAGONAL: '检查相关管线折点，必要时调整为正交走线。',
  DANGLING_END: '检查物流端点及设备端口连接。',
  MISSING_TAG: '在对象属性中补充设备位号。',
  MISSING_STREAM_ID: '在对象属性中补充物流位号。',
  UNCONNECTED_NODE: '核对设备端口及物流连接，不要猜测工艺关系。',
  TEXT_TOO_SMALL: '放大或调整文字后，按最终出图尺寸核对可读性。',
  WHITESPACE_POCKET: '按需调整设备布局，减少图纸内部过大的空白。',
  WHITESPACE_UNBALANCED: '按需调整设备位置，使图面内容分布更均匀。',
  VESSEL_ORIENTATION: '检查塔体图例的外形和朝向；结合已确认的设备数据及图例审核。',
  FLOW_DIRECTION: '核对物流方向；回流和返回物流可能需要逆向走线。',
  PORT_CROWDED: '检查端口位置和标注间距；实际接管须工程复核。',
  PORT_AMBIGUOUS: '核对相关端口的入口、出口和连接关系。'
};
const pidDescriptions = { BOX_OVERLAP: '对象包围框重叠', BOX_TOUCH: '对象包围框间距不足',
  LINE_THROUGH_BOX: '线条穿过对象包围框', LINE_THROUGH_NODE_BOUNDS: '线条进入其他对象包围框',
  LINE_OVERLAP: '线条重叠', CROSSING: '线条交叉' };
const pidGuidance = '检查相关对象的实际轮廓和线条；候选示意线不能仅凭相交判定连接。';
const {readFrame} = require('./review-frame.js');

function summarize(result) {
  const visible = Array.isArray(result.findings) ? result.findings : [];
  return { findings: visible, errors: visible.filter(f => f.severity === 'ERROR').length,
    warnings: visible.filter(f => f.severity === 'WARN').length };
}

function cellLabel(graph, id) {
  const cell = graph.getCellById(id), data = cell?.getData() || {};
  if (!cell) return id;
  const name = [data.tag, data.name].filter(Boolean).join(' · ');
  return name && data.entityId ? `${name} [${data.entityId}]` : (name || id);
}

function routingFallbackLabels(graph) {
  return graph.getEdges().filter(edge => edge.getData()?.entityKind === 'stream' &&
      graph.findViewByCell(edge)?.__aspenRouteFallback)
    .map(edge => cellLabel(graph, edge.id));
}

// Checks the current preset renderer's declared lead and actual X6 port/path data.
// This cannot establish whether a symbol, process connection, or custom geometry is correct.
function portLeadFindings(graph) {
  const findings = [];
  for (const node of graph.getNodes()) {
    const data = node.getData() || {};
    if (data.entityKind !== 'unit' || !data.engineeringShape) continue;
    const ports = data.portPositions, path = node.attr('symbol/d');
    let invalid = !Array.isArray(ports) || typeof path !== 'string';
    const paths = invalid ? new Set() : new Set(path.split(/(?=M\s)/).map(segment => segment.trim()));
    if (!invalid) for (const p of ports) {
      if (!p || typeof p.id !== 'string') { invalid = true; break; }
      const first = p.lead?.[0], actual = node.getPort(p.id)?.args;
      const validPoints = Array.isArray(p.lead) && p.lead.length >= 2 && p.lead.every(q =>
        Array.isArray(q) && q.length === 2 && q.every(Number.isFinite));
      if (!validPoints || !Number.isFinite(p.x) || !Number.isFinite(p.y) ||
          first[0] !== p.x || first[1] !== p.y || actual?.x !== p.x || actual?.y !== p.y ||
          !paths.has('M ' + p.lead.map(q => q.join(' ')).join(' L '))) { invalid = true; break; }
    }
    if (invalid) findings.push({code:'PORT_LEAD_MISMATCH',severity:'ERROR',objects:[node.id]});
  }
  return findings;
}

function findingTargets(finding, labels, graph) {
  const resolved = [];
  for (const id of finding.objects || []) {
    const label = /^label(\d+)$/.exec(id);
    if (label) {
      const text = labels[Number(label[1])];
      if (!text) continue;
      const owner = text.closest('.x6-cell'), cellId = owner?.getAttribute('data-cell-id');
      const title = text.querySelector('tspan')?.textContent || text.textContent || '';
      resolved.push({element: text.closest('.x6-edge-label') || text, cellId,
        label: `标注“${title.trim().replace(/\s+/g, ' ').slice(0, 35)}”${cellId && graph.getCellById(cellId) ? `（${cellLabel(graph,cellId)}）` : ''}`});
    } else {
      const cell = graph.getCellById(id), view = cell && graph.findViewByCell(cell);
      if (view?.container) resolved.push({element:view.container, cellId:id, label:cellLabel(graph,id)});
    }
  }
  return resolved;
}

function matrixInViewport(element, viewport) {
  const a = viewport.getCTM();
  const b = element.getCTM();
  if (!a || !b) throw new Error('画布尚未完成渲染');
  return a.inverse().multiply(b);
}

function geometryBox(element, viewport) {
  const b = element.getBBox(), m = matrixInViewport(element, viewport);
  const points = [[b.x,b.y],[b.x+b.width,b.y],[b.x,b.y+b.height],[b.x+b.width,b.y+b.height]]
    .map(([x,y]) => new DOMPoint(x,y).matrixTransform(m));
  const xs = points.map(p => p.x), ys = points.map(p => p.y);
  return [Math.min(...xs), Math.min(...ys), Math.max(...xs)-Math.min(...xs), Math.max(...ys)-Math.min(...ys)];
}

// P&ID candidates have a large transparent hit target. Check the painted
// symbol paths instead; their labels are collected separately below.
function paintedBox(boxes) {
  boxes=boxes.filter(box => Array.isArray(box) && box.length === 4 && box.every(Number.isFinite));
  if (!boxes.length) return null;
  const left=Math.min(...boxes.map(b=>b[0]))-1, top=Math.min(...boxes.map(b=>b[1]))-1;
  const right=Math.max(...boxes.map(b=>b[0]+b[2]))+1, bottom=Math.max(...boxes.map(b=>b[1]+b[3]))+1;
  return [left,top,right-left,bottom-top];
}
function pidSymbolBox(node, container, viewport) {
  const cell = Array.from(container.querySelectorAll('.x6-node')).find(x => x.getAttribute('data-cell-id') === node.id);
  const paths = cell && Array.from(cell.querySelectorAll(':scope > path')).filter(p =>
    p.getAttribute('d') && p.getAttribute('stroke') && p.getAttribute('stroke') !== 'none');
  if (!paths?.length) return null;
  return paintedBox(paths.map(path => geometryBox(path, viewport)));
}

function pathPoints(path, viewport) {
  const length = path.getTotalLength(), matrix = matrixInViewport(path, viewport);
  if (!Number.isFinite(length) || length <= 0) throw new Error('管线几何无效');
  // X6 的正交路径以绝对 M/L 输出；直接读取拐点，避免采样跨越拐角制造虚假斜线。
  const d = path.getAttribute('d') || '';
  if (/^[ML\d.,\s+\-eE]+$/.test(d)) {
    const nums = (d.match(/[+-]?(?:\d*\.\d+|\d+\.?\d*)(?:e[+-]?\d+)?/gi) || []).map(Number);
    if (nums.length >= 4 && nums.length % 2 === 0) {
      const exact = [];
      for (let i = 0; i < nums.length; i += 2) {
        const p = new DOMPoint(nums[i], nums[i+1]).matrixTransform(matrix); exact.push([p.x,p.y]);
      }
      return exact;
    }
  }
  const count = Math.min(250, Math.max(1, Math.ceil(length / 8)));
  const points = [];
  for (let i = 0; i <= count; i++) {
    const p = path.getPointAtLength(length * i / count).matrixTransform(matrix);
    const point = [p.x, p.y];
    if (points.length >= 2) {
      const a = points[points.length - 2], b = points[points.length - 1];
      const cross = (b[0]-a[0])*(point[1]-b[1])-(b[1]-a[1])*(point[0]-b[0]);
      if (Math.abs(cross) < 0.01 && (b[0]-a[0])*(point[0]-b[0])+(b[1]-a[1])*(point[1]-b[1]) >= 0) points.pop();
    }
    points.push(point);
  }
  return points;
}

// Jumpover's SVG path includes decorative Bézier arcs. X6's routed centerline
// retains the actual bends and endpoints, so crossings stay visible to the
// checker without treating the arc itself as a diagonal pipe segment.
function routeCenterline(view) {
  if (!view || !Array.isArray(view.routePoints)) return null;
  const points = [view.sourcePoint, ...view.routePoints, view.targetPoint];
  if (!points.every(p => p && Number.isFinite(p.x) && Number.isFinite(p.y))) return null;
  return points.map(p => [p.x, p.y]);
}

function capture(graph, container, options = {}) {
  const pid = options.kind === 'pid';
  if (options.intendedWidthMm !== undefined && (!Number.isFinite(options.intendedWidthMm) || options.intendedWidthMm < 10 || options.intendedWidthMm > 5000))
    throw new Error('预计出图内容宽度须在 10 至 5000 mm 之间');
  if (options.intendedHeightMm !== undefined && (!Number.isFinite(options.intendedHeightMm) || options.intendedHeightMm < 10 || options.intendedHeightMm > 5000))
    throw new Error('预计出图内容高度须在 10 至 5000 mm 之间');
  const viewport = container.querySelector('.x6-graph-svg-viewport');
  if (!viewport) throw new Error('画布尚未完成渲染');
  if (graph.getCells().some(cell => !cell.isVisible())) throw new Error('存在隐藏图元；请显示全部图层或对象后重新检查');
  const nodes = graph.getNodes().filter(node => node.getData()?.entityKind !== 'annotation-text').map(node => {
    const p = node.getPosition(), size = node.getSize(), data = node.getData() || {};
    const painted = pid && data.entityKind === 'pid-item' ? pidSymbolBox(node,container,viewport) : null;
    const inlineValve=pid && data.entityKind==='pid-item' && data.kind==='valve' && data.inlineAnchor;
    const boundId=inlineValve && (data.streamId?.startsWith('utility:') ? `pid-util-pipe:${data.streamId.slice(8)}` : `stream:${data.streamId}`);
    return { id: node.id, kind: inlineValve ? 'pfd-valve' : data.entityKind === 'pfd-control' ? `pfd-${data.kind}` : data.entityKind === 'boundary' ? 'boundary' : data.entityKind === 'junction' ? 'junction' : (pid && data.entityKind === 'pid-junction') ? 'node' : (kinds[data.unitType] || 'equipment'),
      tag: data.entityKind === 'unit' ? (data.tag || '') : '', bbox: painted || [p.x,p.y,size.width,size.height], texts: [],
      ...(options.editTaps && data.entityKind==='unit' ? {taps:measuredTaps(node)} : {}),
      ...(boundId ? {bound_stream:boundId,pipe_center:[p.x+48,p.y+50]} : {}),
      ...(data.entityKind === 'pfd-control' ? (data.equipmentAnchor
        ? {bound_unit:`unit:${data.equipmentAnchor.unit_id}`} : {bound_stream:`stream:${data.streamId}`}) : {}) };
  });
  const labels = [], labelElements = [];
  const edgeGeometry = edge => {
    const element = Array.from(container.querySelectorAll('.x6-edge')).find(x => x.getAttribute('data-cell-id') === edge.id);
    const path = element && element.querySelector('path[pointer-events="none"]');
    if (!path) throw new Error(`无法读取管线 ${edge.id}`);
    const points = routeCenterline(graph.findViewByCell(edge)) || pathPoints(path, viewport);
    return { id: edge.id, from: edge.getSource().cell, to: edge.getTarget().cell, stream: edge.getData()?.tag || '',
      points, arrow_end: !!path.getAttribute('marker-end') };
  };
  const edges = graph.getEdges().filter(edge => pid
    ? ['stream', 'pid-stream', 'pid-annotation', 'pid-signal', 'pid-utility-pipe', 'annotation'].includes((edge.getData() || {}).entityKind)
    : (edge.getData() || {}).entityKind === 'stream').map(edgeGeometry);
  const annotations = pid ? [] : graph.getEdges().filter(edge => (edge.getData() || {}).entityKind === 'annotation').map(edgeGeometry);
  const controlLeads = pid ? [] : graph.getEdges().filter(edge => edge.getData()?.entityKind === 'pfd-lead')
    .map(edge => ({...edgeGeometry(edge), ...(edge.getData().unitId
      ? {bound_unit:`unit:${edge.getData().unitId}`} : {bound_stream:`stream:${edge.getData().streamId}`})}));
  const controlSignals = pid ? [] : graph.getEdges().filter(edge => edge.getData()?.entityKind === 'pfd-signal').map(edgeGeometry);
  const portLeads = [];
  if (!pid) for (const node of graph.getNodes()) {
    const data=node.getData() || {};
    if (data.entityKind !== 'unit' || !data.engineeringShape) continue;
    if (node.getAngle?.() || !Array.isArray(data.portPositions)) throw new Error('无法检查设备端口引线，请重新打开图纸');
    const position=node.getPosition();
    for (const port of data.portPositions) {
      if (!Array.isArray(port.lead) || port.lead.length < 2 || !port.lead.every(p=>Array.isArray(p)&&p.length===2&&p.every(Number.isFinite)))
        throw new Error('无法检查设备端口引线，请重新打开图纸');
      portLeads.push({owner:node.id,points:port.lead.map(([x,y])=>[x+position.x,y+position.y])});
    }
  }
  for (const text of container.querySelectorAll('.x6-node text, .x6-edge-label text')) {
    if (!text.textContent.trim()) continue;
    const cell = text.closest('.x6-cell'), cellId = cell?.getAttribute('data-cell-id');
    const owner = cell?.classList.contains('x6-node') && graph.getCellById(cellId)?.getData()?.entityKind !== 'annotation-text' ? cellId : undefined;
    const annotationOwner = cellId && graph.getCellById(cellId)?.getData()?.entityKind === 'annotation' ? cellId : undefined;
    const edgeOwner = !pid && cellId && graph.getCellById(cellId)?.getData()?.entityKind === 'stream' && text.closest('.x6-edge-label')?.getAttribute('data-index') === '0' ? cellId : undefined;
    const unitName = !pid && owner && graph.getCellById(owner)?.getData()?.engineeringShape && text === Array.from(cell.querySelectorAll('text')).at(-1);
    // Check each actual line of a P&ID edge label. Treating multiline text as
    // one box hides overlaps between its own lines, which are exported as
    // separate editable CAD text entities.
    const spans=pid && !owner ? [...text.querySelectorAll('tspan')].filter(part=>part.textContent.trim()) : [];
    for(const part of spans.length>1 ? spans : [text]) {
      labels.push({ text: part.textContent.trim(), bbox: geometryBox(part, viewport), font_size: Number(text.getAttribute('font-size')) || 12,
        ...(unitName ? {node_role:'unit_name'} : {}),
        ...(owner ? { owner, kind: 'node' } : { kind: 'label' }), ...(annotationOwner ? { annotation_owner: annotationOwner } : {}),
        ...(edgeOwner ? { edge_owner: edgeOwner } : {}) });
      labelElements.push(part);
    }
  }
  if (!nodes.length || !edges.length) throw new Error('图纸没有足够的设备或管线');
  const boxes = [...nodes.map(n => n.bbox), ...labels.map(l => l.bbox)];
  const allPoints = [...edges.flatMap(e => e.points), ...annotations.flatMap(e => e.points), ...controlLeads.flatMap(e=>e.points),
    ...controlSignals.flatMap(e=>e.points), ...boxes.flatMap(([x,y,w,h]) => [[x,y],[x+w,y+h]])];
  const minX = Math.min(...allPoints.map(p => p[0])) - 50, minY = Math.min(...allPoints.map(p => p[1])) - 50;
  const maxX = Math.max(...allPoints.map(p => p[0])) + 50, maxY = Math.max(...allPoints.map(p => p[1])) + 50;
  for (const box of boxes) { box[0] -= minX; box[1] -= minY; }
  // Candidate taps, equipment boxes and pipes must share the same page origin.
  for (const node of nodes) for (const tap of node.taps || []) { tap.x-=minX; tap.y-=minY; }
  for (const node of nodes) if (node.pipe_center) { node.pipe_center[0]-=minX;node.pipe_center[1]-=minY; }
  for (const edge of [...edges, ...annotations, ...controlLeads, ...controlSignals, ...portLeads]) for (const point of edge.points) { point[0] -= minX; point[1] -= minY; }
  const result = { name: '当前画布', kind: pid ? 'pid' : 'pfd', canvas: { width: maxX-minX, height: maxY-minY,
    ...(options.intendedWidthMm !== undefined ? {intended_width_mm:options.intendedWidthMm} : {}),
    ...(options.intendedHeightMm !== undefined ? {intended_height_mm:options.intendedHeightMm} : {}) }, nodes, edges, annotations, labels, ...(!pid ? {frame:options.frame || readFrame(container),port_leads:portLeads, control_leads:controlLeads, control_signals:controlSignals} : {}) };
  Object.defineProperty(result, 'labelElements', {value:labelElements});
  return result;
}

function readableWidthEstimate(widthMm, minFontPt) {
  if (!Number.isFinite(widthMm) || widthMm <= 0 || !Number.isFinite(minFontPt) || minFontPt <= 0 || minFontPt >= 5) return null;
  const result = Math.ceil(widthMm * 5 / minFontPt);
  return Number.isSafeInteger(result) ? result : null;
}

function mountReview(graph, container, shell, options = {}) {
  const pid = options.kind === 'pid';
  // 面板随画布重建而重新挂载，此前的检查结果对新画布无效。
  if (options.onSummary) options.onSummary(null);
  const panel = document.createElement('div');
  panel.className = 'pfd-review';
  const button = document.createElement('button');
  button.type = 'button'; button.textContent = '检查当前布局';
  const widthLabel = document.createElement('label'); widthLabel.className = 'review-width';
  widthLabel.append('可用图面内容宽度（mm）');
  const widthInput = document.createElement('input'); widthInput.type='number'; widthInput.min='10'; widthInput.max='5000'; widthInput.step='1'; widthInput.value=options.a1?'752':'420';
  widthLabel.append(widthInput);
  const heightLabel = document.createElement('label'); heightLabel.className = 'review-height';
  heightLabel.append('可用图面内容高度（mm，可留空）');
  const heightInput = document.createElement('input'); heightInput.type='number'; heightInput.min='10'; heightInput.max='5000'; heightInput.step='1'; heightInput.placeholder='不限定';
  if(options.a1)heightInput.value='465';
  heightLabel.append(heightInput);
  const status = document.createElement('div'); status.setAttribute('role', 'status');
  status.textContent = pid ? '仅检查示意画布的有限几何，不能判断连接关系或工程设计。高度留空时不检查高度限制；尺寸不设置打印纸张。' : '检查设备、物流及文字；高度留空时不检查高度限制，尺寸不设置打印纸张。自由线条检查有限几何接触。';
  const routeWarning = document.createElement('div'); routeWarning.setAttribute('role', 'status');
  routeWarning.className = 'route-warning'; routeWarning.hidden = true;
  const details = document.createElement('details');
  const summary = document.createElement('summary'); summary.textContent = '检查结果';
  const list = document.createElement('ol');
  const pages = document.createElement('nav'); pages.setAttribute('aria-label', '布局检查问题分页');
  details.append(summary, list, pages);
  const sizeAdvice = document.createElement('p'); sizeAdvice.className = 'review-scope review-size-advice'; details.append(sizeAdvice);
  const scope = document.createElement('p'); scope.className = 'review-scope'; details.append(scope);
  panel.append(button, widthLabel, heightLabel, routeWarning, status);
  if (pid) {
    const notice = document.createElement('p'); notice.className = 'review-scope';
    notice.textContent = '仅核对有限几何；不检查连接、仪表回路、端口、线型、流向和图框，包围框可能误报。需人工审核。';
    panel.append(notice);
  }
  panel.append(details);
  const toggle = document.createElement('button');
  toggle.type = 'button'; toggle.className = 'review-toggle'; toggle.textContent = '展开布局检查';
  toggle.setAttribute('aria-expanded', 'false');
  if (shell.closest('.pfd-canvas-shell, .pid-canvas-shell')) panel.classList.add('review-collapsed');
  toggle.addEventListener('click', () => {
    const collapsed = panel.classList.toggle('review-collapsed');
    toggle.textContent = collapsed ? '展开布局检查' : '收起布局检查';
    toggle.setAttribute('aria-expanded', String(!collapsed));
  });
  panel.append(toggle); shell.append(panel);
  let revision = 0, disposed = false, hasRun = false, highlighted = [], routeFrame = 0;
  const scheduleRouteWarning = () => {
    cancelAnimationFrame(routeFrame);
    routeFrame = requestAnimationFrame(() => {
      if (disposed) return;
      const names = routingFallbackLabels(graph);
      routeWarning.hidden = !names.length;
      routeWarning.textContent = names.length ? `有 ${names.length} 条物流无法完成自动避障，已使用备用走线：${names.slice(0, 3).join('、')}${names.length > 3 ? '等' : ''}。请检查布局并调整。` : '';
    });
  };
  const clearHighlight = () => { for (const element of highlighted) element.classList.remove('layout-review-highlight'); highlighted = []; };
  const clearFindings = () => { list.replaceChildren(); pages.replaceChildren(); details.open = false; summary.textContent = '检查结果'; sizeAdvice.textContent = ''; scope.textContent = ''; };
  const changed = () => { revision++; clearHighlight(); if (hasRun) { status.textContent = '画布已变更，请重新检查。'; if (options.onSummary) options.onSummary(null); } clearFindings(); };
  const basisChanged = () => { changed(); if (hasRun) status.textContent = '检查依据已变更，请重新检查。'; };
  const frameObserver = !pid && new MutationObserver(basisChanged);
  if(frameObserver)for (const field of container.closest('.drawing-sheet')?.querySelectorAll(
    '[data-review-title],[data-review-source],[data-review-status]') || [])
    frameObserver.observe(field,{childList:true,characterData:true,subtree:true});
  widthInput.addEventListener('input', basisChanged); heightInput.addEventListener('input', basisChanged);
  const geometryEvents = ['node:added','node:removed','edge:added','edge:removed',
    'node:change:position','node:change:size','node:change:angle','node:change:data','node:change:ports','node:change:attrs','node:change:visible',
    'edge:change:vertices','edge:change:labels','edge:change:source','edge:change:target','edge:change:visible',
    'edge:change:router','edge:change:connector','edge:change:attrs','edge:change:data'];
  for (const event of geometryEvents) graph.on(event, changed);
  graph.on('aspen:route-status', scheduleRouteWarning); graph.on('render:done', scheduleRouteWarning);
  button.addEventListener('click', async () => {
    const checked = revision; hasRun = true;
    clearHighlight(); button.disabled = true; status.textContent = '正在检查画布几何…'; clearFindings();
    try {
      const width = widthInput.value.trim() ? Number(widthInput.value) : NaN;
      const height = heightInput.value.trim() ? Number(heightInput.value) : undefined;
      const spec = capture(graph, container, {...options, intendedWidthMm:width, ...(height !== undefined ? {intendedHeightMm:height} : {})});
      const response = await fetch('/api/pfd/layout-review', { method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify(spec) });
      const result = await response.json();
      if (!response.ok) throw new Error(result.error?.message || '布局检查失败');
      if (!pid && spec.labels.some(label=>label.edge_owner) && result.metrics?.label_association_checked !== true)
        throw new Error('当前服务未确认物流名称归属检查，请更新服务后重新检查');
      if (!pid && result.metrics?.unit_port_labels_checked !== true)
        throw new Error('当前服务未确认设备名称与端口引线检查，请更新服务后重新检查');
      if (!pid && (typeof result.metrics?.unit_port_labels_complete !== 'boolean' ||
          (!result.metrics.unit_port_labels_complete && !(result.findings || []).some(f=>f.code==='UNIT_NAME_PORT_CHECK_INCOMPLETE' && f.severity==='ERROR'))))
        throw new Error('当前服务未确认端口引线检查的完整性，请更新服务后重新检查');
      if (!pid && (result.metrics?.control_signals !== spec.control_signals.length ||
          (result.metrics?.control_signal_crossings_checked !== true && !result.findings?.some(f=>f.code==='CONTROL_CHECK_INCOMPLETE')) ||
          typeof result.metrics?.frame_title_present !== 'boolean' || typeof result.metrics?.frame_footer_present !== 'boolean'))
        throw new Error('未能确认图签与控制信号线检查结果，请更新服务后重试');
      if (height !== undefined) {
        const expected = Math.min(width, height * spec.canvas.width / spec.canvas.height), actual = result.metrics?.effective_content_width_mm;
        if (result.metrics?.requested_content_height_mm !== height || !Number.isFinite(actual) || Math.abs(actual-expected)>Math.max(1e-6,expected*1e-9))
          throw new Error('当前服务未确认高度约束，请更新服务后重新检查');
      }
      if (disposed) return;
      if (revision !== checked) { status.textContent = '检查期间画布已变更；请重新检查。'; return; }
      const report = summarize({...result, findings:[...(result.findings || []), ...portLeadFindings(graph)]});
      if (options.onSummary) options.onSummary({ errors: report.errors, warnings: report.warnings });
      const effectiveWidth = height === undefined ? width : result.metrics.effective_content_width_mm;
      const estimatedWidth = readableWidthEstimate(effectiveWidth, result.metrics?.effective_font_pt_min);
      const estimatedHeight = estimatedWidth && height !== undefined ? Math.ceil(estimatedWidth * spec.canvas.height / spec.canvas.width) : null;
      sizeAdvice.textContent = estimatedWidth && report.findings.some(f=>f.code==='TEXT_TOO_SMALL')
        ? `按当前字体和布局估算，最小文字达到 5 pt 需约 ${estimatedWidth} mm 图面内容宽度${estimatedHeight ? `、${estimatedHeight} mm 内容高度` : ''}。请到「图册与图签」使用 A3 自动分幅，或检查 A1 纸空间分幅。` : '';
      const notable = report.findings.filter(f => f.severity !== 'INFO').map(finding => ({finding, targets:findingTargets(finding, spec.labelElements, graph)}));
      status.textContent = report.errors || report.warnings
        ? `${pid ? '有限几何检查' : '检查完成'}：${report.errors} 项错误，${report.warnings} 项提示。${notable.some(x => x.targets.length) ? '点击问题可定位。' : ''}`
        : (pid ? '有限几何检查未发现问题；其余内容未检查。' : '检查完成：未发现画布几何错误或提示。');
      summary.textContent = notable.length ? `问题详情（${notable.length} 项）` : '检查范围与说明';
      details.open = true;
      scope.textContent = (height === undefined
        ? `文字大小按图面内容宽 ${width} mm 估算；未限定高度，请核对实际出图尺寸。`
        : `按可用内容框 ${width} × ${height} mm 等比缩放，预计图形宽 ${effectiveWidth.toFixed(1)} mm；请核对实际出图尺寸。`) + ' 此处不设置打印纸张。' + (pid ? '仅检查有限的包围框、线段和文字几何；不检查拓扑、仪表回路、端口、线型、流向或图框。候选连线与交叉不代表工程连接；须人工核对。' : ' 图名、来源、审核状态仅检查是否填写。测点、实际接管和控制逻辑须工程审核。自由线条检查自身及与对象、文字包围框和其他线条的有限接触；不验证实际轮廓、工艺设计或工程规范。');
      const showPage = offset => {
        clearHighlight(); list.replaceChildren(); pages.replaceChildren(); list.start = offset + 1;
        for (const {finding, targets} of notable.slice(offset, offset + 20)) {
          const item = document.createElement('li');
          const title = `${finding.severity === 'ERROR' ? '错误' : '提示'}：${(pid && pidDescriptions[finding.code]) || descriptions[finding.code] || finding.code}`;
          const label = document.createElement(targets.length ? 'button' : 'strong');
          if (targets.length) {
            label.type = 'button'; label.className = 'review-locate';
            label.addEventListener('click', () => {
              clearHighlight();
              for (const target of targets) { target.element.classList.add('layout-review-highlight'); highlighted.push(target.element); }
              const cell = targets.map(t => graph.getCellById(t.cellId)).find(Boolean);
              if (cell) graph.centerCell(cell);
            });
          }
          label.textContent = title + (targets.length ? ' · 定位' : ''); item.append(label);
          if (targets.length) { const names = document.createElement('div'); names.className = 'review-objects'; names.textContent = targets.map(t => t.label).join(' / '); item.append(names); }
          const help = document.createElement('div'); help.className = 'review-advice';
          const nodeLabel = targets.some(t => t.label.startsWith('标注') && t.cellId?.startsWith('unit:'));
          help.textContent = pid ? pidGuidance : nodeLabel && ['LABEL_BOX', 'LABEL_LINE', 'LABEL_LABEL'].includes(finding.code)
            ? '移动相关设备或调整管线，避免设备文字与其他对象重叠。'
            : (guidance[finding.code] || '请核对相关对象的图面位置及连接。');
          item.append(help); list.append(item);
        }
        if (notable.length > 20) {
          const position = document.createElement('span');
          position.textContent = `第 ${offset + 1}–${Math.min(offset + 20, notable.length)} 项 / 共 ${notable.length} 项`;
          const previous = document.createElement('button'); previous.type = 'button'; previous.textContent = '上一页问题';
          previous.disabled = offset === 0; previous.addEventListener('click', () => showPage(Math.max(0, offset - 20)));
          const next = document.createElement('button'); next.type = 'button'; next.textContent = '下一页问题';
          next.disabled = offset + 20 >= notable.length; next.addEventListener('click', () => showPage(offset + 20));
          pages.append(previous, position, next);
        }
      };
      showPage(0);
    } catch (error) { if (!disposed) { status.textContent = `未完成布局检查：${error.message}`; if (options.onSummary) options.onSummary(null); } }
    finally { if (!disposed) button.disabled = false; }
  });
  return () => { disposed = true; if(frameObserver)frameObserver.disconnect(); cancelAnimationFrame(routeFrame); clearHighlight(); for (const event of geometryEvents) graph.off(event, changed); graph.off('aspen:route-status', scheduleRouteWarning); graph.off('render:done', scheduleRouteWarning); panel.remove(); };
}

module.exports = { capture, mountReview, summarize, findingTargets, routeCenterline, routingFallbackLabels, portLeadFindings, readableWidthEstimate, paintedBox };
