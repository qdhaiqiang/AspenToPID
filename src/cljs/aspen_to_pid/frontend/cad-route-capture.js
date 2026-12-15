/* Capture the paths X6 actually painted, in graph-local coordinates. */
const {toBox} = require('./auto-labels.js');

function measuredLabelBox(element, viewport) {
  const m=viewport.getCTM().inverse().multiply(element.getCTM());
  const angle=Math.atan2(m.b,m.a)*180/Math.PI;
  if (Math.abs(angle)<0.001) return toBox(element,viewport);
  const b=element.getBBox(), cx=b.x+b.width/2, cy=b.y+b.height/2;
  const w=b.width*Math.hypot(m.a,m.b), h=b.height*Math.hypot(m.c,m.d);
  return {x:m.a*cx+m.c*cy+m.e-w/2,y:m.b*cx+m.d*cy+m.f-h/2,w,h,rotation:angle};
}
function captureEdgeLabels(container, viewport, id) {
  const labels = [];
  for (const group of container.querySelectorAll('.x6-edge-label')) {
    for (const element of group.querySelectorAll('text,rect,line')) {
      const name = element.tagName.toLowerCase();
      if (name === 'text') {
        const spans = [...element.querySelectorAll('tspan')];
        for (const part of spans.length ? spans : [element]) {
          const text = part.textContent || '';
          if (!text.trim()) continue;
          const b = measuredLabelBox(part, viewport);
          if (![b.x,b.y,b.w,b.h].every(Number.isFinite) || b.w <= 0 || b.h <= 0)
            throw Error(`图纸文字尚未完成测量：${id}`);
          labels.push({kind:'text',text, ...b});
        }
      } else if (name === 'rect') {
        const b = measuredLabelBox(element, viewport);
        if (![b.x,b.y,b.w,b.h].every(Number.isFinite) || b.w <= 0 || b.h <= 0)
          throw Error(`图纸编号框尚未完成测量：${id}`);
        const style = getComputedStyle(element);
        const visiblePaint = value => !!value && value !== 'none' && value !== 'transparent' && !/^rgba\([^)]*,\s*0(?:\.0+)?\s*\)$/.test(value);
        labels.push({kind:'rect', ...b, fill:visiblePaint(style.fill), stroke:visiblePaint(style.stroke)});
      } else {
        const m=viewport.getCTM().inverse().multiply(element.getCTM());
        const coordinates=['x1','y1','x2','y2'].map(k=>Number(element.getAttribute(k) || 0));
        const [x1,y1,x2,y2]=coordinates;
        const p=(x,y)=>({x:m.a*x+m.c*y+m.e,y:m.b*x+m.d*y+m.f});
        const a=p(x1,y1),b=p(x2,y2);
        if (![a.x,a.y,b.x,b.y].every(Number.isFinite)) throw Error(`图纸编号引线无效：${id}`);
        labels.push({kind:'line',x1:a.x,y1:a.y,x2:b.x,y2:b.y});
      }
    }
  }
  return labels;
}
function capture(graph, snapshot) {
  const result = {version: 2, plot_format: 1, streams: {}, anchor_routes: {}, controls: {}, leads: {}, signals: {}};
  const edgePath = (id) => {
    const cell = graph.getCellById(id);
    const view = cell && graph.findViewByCell(cell);
    const path = view?.container?.querySelector('path[pointer-events="none"]');
    const d = path?.getAttribute('d');
    if (!cell || cell.isVisible?.() === false || typeof d !== 'string' || !d || d.length > 50000)
      throw Error(`图面路线尚未完成或被隐藏：${id}`);
    return d;
  };
  const streams = snapshot?.case?.streams;
  if (!Array.isArray(streams) || !streams.length || streams.length > 500)
    throw Error('图纸物流无法用于 CAD 导出');
  const viewport = graph.container?.querySelector('.x6-graph-svg-viewport');
  if (graph.container && !viewport) throw Error('PFD 画布尚未完成渲染，无法采集标注');
  if (viewport) result.labels = {};
  for (const stream of streams) {
    const id = `stream:${stream.id}`;
    result.streams[stream.id] = edgePath(id);
    const view = graph.findViewByCell(graph.getCellById(id));
    if (viewport) result.labels[stream.id] = captureEdgeLabels(view.container, viewport, id);
    const points = [view?.sourcePoint, ...(view?.routePoints || []), view?.targetPoint];
    if (!Array.isArray(view?.routePoints) || points.some(p => !Number.isFinite(p?.x) || !Number.isFinite(p?.y)))
      throw Error(`物流锚点尚未完成：${id}`);
    result.anchor_routes[stream.id] = points.map(p => ({x: p.x, y: p.y}));
  }
  const items = (snapshot.pid?.items || []).filter(item => !item.stream_id?.startsWith('utility:') && (item.pfd_anchor || item.equipment_anchor) && item.status !== 'rejected');
  const ids = new Set(items.map(item => item.id));
  for (const item of items) {
    const node = graph.getCellById(`pfd-control:${item.id}`);
    if (!node || node.isVisible?.() === false) throw Error(`阀门或仪表尚未完成或被隐藏：${item.id}`);
    const p = node.getPosition(), s = node.getSize();
    const center = {x: p.x + s.width / 2, y: p.y + s.height / 2};
    if (![center.x, center.y].every(Number.isFinite)) throw Error(`阀门或仪表位置无效：${item.id}`);
    result.controls[item.id] = center;
    if (item.kind === 'instrument') result.leads[item.id] = edgePath(`pfd-lead:${item.id}`);
  }
  for (const signal of snapshot.pid?.signals || []) {
    if (signal.state === 'draft' && ids.has(signal.source_id) && ids.has(signal.target_id))
      result.signals[signal.id] = edgePath(`pfd-signal:${signal.id}`);
  }
  return result;
}
function capturePid(graph) {
  const result = {version: 3, plot_format: 2, kind: 'pid', nodes: {}, edges: {}};
  const viewport = graph.container?.querySelector('.x6-graph-svg-viewport');
  if (graph.container && !viewport) throw Error('P&ID 画布尚未完成渲染，无法采集标注');
  if (viewport) result.labels = {};
  const anchorStreams = new Set();
  const nodeKinds = new Set(['unit', 'boundary', 'pid-item', 'pid-legend', 'pid-utility', 'pid-relief']);
  const edgeKinds = new Set(['stream', 'pid-lead', 'pid-signal', 'pid-utility-pipe']);
  for (const node of graph.getNodes()) {
    if (!nodeKinds.has(node.getData()?.entityKind)) continue;
    if (node.isVisible?.() === false) throw Error(`P&ID 对象被隐藏：${node.id}`);
    const p = node.getPosition();
    if (![p.x, p.y].every(Number.isFinite)) throw Error(`P&ID 对象坐标无效：${node.id}`);
    result.nodes[node.id] = {x: p.x, y: p.y};
    if (viewport && node.getData()?.inlineAnchor && node.getData().kind === 'valve') {
      const x=node.attr('name/refX'), y=node.attr('name/refY'), align=node.attr('name/textAnchor');
      if (Number.isFinite(x) && Number.isFinite(y) && ['start','middle','end'].includes(align)) {
        (result.valve_labels ||= {})[node.id] = {x,y,align};
      }
    }
    if (node.getData()?.inlineAnchor) anchorStreams.add(node.getData().streamId);
  }
  for (const edge of graph.getEdges()) {
    if (!edgeKinds.has(edge.getData()?.entityKind)) continue;
    const view = graph.findViewByCell(edge);
    const d = view?.container?.querySelector('path[pointer-events="none"]')?.getAttribute('d');
    if (edge.isVisible?.() === false || typeof d !== 'string' || !d || d.length > 50000)
      throw Error(`P&ID 路线尚未完成或被隐藏：${edge.id}`);
    result.edges[edge.id] = d;
    if (viewport) result.labels[edge.id] = captureEdgeLabels(view.container, viewport, edge.id);
  }
  if (!Object.keys(result.nodes).length || !Object.keys(result.edges).length)
    throw Error('请先打开已保存的 P&ID 并等待绘图完成');
  if (anchorStreams.size) {
    result.anchor_routes = {};
    for (const id of anchorStreams) {
      const edgeId=id.startsWith('utility:') ? `pid-util-pipe:${id.slice(8)}` : `stream:${id}`;
      const edge=graph.getCellById(edgeId), view=edge && graph.findViewByCell(edge);
      const points=[view?.sourcePoint,...(view?.routePoints || []),view?.targetPoint];
      if(!Array.isArray(view?.routePoints) || points.some(p=>!Number.isFinite(p?.x)||!Number.isFinite(p?.y)))
        throw Error(`P&ID 管线锚点尚未完成：${id}`);
      result.anchor_routes[id]=points.map(p=>({x:p.x,y:p.y}));
    }
  }
  return result;
}
module.exports = {capture, capturePid, captureEdgeLabels};
