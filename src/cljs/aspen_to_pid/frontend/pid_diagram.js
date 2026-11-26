/* 候选仅声明关联物流；没有明确拓扑时不绘制阀门接管或仪表控制线。 */
const { layoutDiagram } = require('./diagram.js');
const { findSymbol, fitPath, defaultValve } = require('./pfd-control-layer.js');
const { textBox } = require('./drawing-tools.js');

// 为候选符号留出水平空间；设备坐标仍以 PFD 坐标持久化。
const HORIZONTAL_SPACING = 1.7;
const pidToPfdX = x => x / HORIZONTAL_SPACING;
const pfdToPidScale = HORIZONTAL_SPACING;

// 候选配色与 PFD 管线对象层保持一致：已确认蓝实线，未确认橙虚线。
const STATUS_COLOR = item => item.status === 'confirmed' ? '#286392' : '#a66e24';
const STATUS_TEXT = item => item.status === 'confirmed' ? '已确认候选'
  : item.status === 'needs-review' ? '待复核' : '待审核';
const ITEM_SIZE = { instrument: {width: 76, height: 96}, valve: {width: 96, height: 92} };

// 仪表气泡按 HG/T 20505 / ISA-5.1 惯例自绘（安装位置未区分，待工程核对）；
// 位号拆为功能字母与回路号，数据缺失的部分在气泡内标待定。
function bubbleLetters(item) {
  const fromTag = typeof item.tag === 'string' ? item.tag.replace(/[\d\s-]+/g, '') : '';
  if (fromTag) return fromTag;
  if (typeof item.symbol_code === 'string' && item.symbol_code) return item.symbol_code;
  const fromFunction = typeof item.function === 'string' ? item.function.slice(0, 4) : '';
  return fromFunction || '?';
}
function bubbleLoop(item) {
  const match = typeof item.tag === 'string' ? item.tag.match(/(\d+)/) : null;
  return match ? match[1] : '待定';
}

function instrumentNode(item, pos, streamId) {
  const color = STATUS_COLOR(item);
  return {id:`pid:${item.id}`,x:pos.x,y:pos.y,width:ITEM_SIZE.instrument.width,height:ITEM_SIZE.instrument.height,shape:'rect',
    markup:[{tagName:'rect',selector:'hit'},{tagName:'rect',selector:'mask'},{tagName:'path',selector:'bubble'},{tagName:'path',selector:'divider'},
      {tagName:'text',selector:'letters'},{tagName:'text',selector:'loop'},
      {tagName:'text',selector:'name'},{tagName:'text',selector:'status'}],
    attrs:{hit:{x:0,y:0,width:ITEM_SIZE.instrument.width,height:ITEM_SIZE.instrument.height,fill:'transparent',stroke:'none',pointerEvents:'all'},
      mask:{x:12,y:6,width:52,height:52,rx:26,ry:26,fill:'#fff',stroke:'none',pointerEvents:'none'},
      bubble:{d:'M 38 6 A 26 26 0 1 1 37.999 6',fill:'none',stroke:color,strokeWidth:1.6,pointerEvents:'none'},
      divider:{d:'M 12 32 L 64 32',fill:'none',stroke:color,strokeWidth:1.2,pointerEvents:'none'},
      letters:{text:bubbleLetters(item),refX:'50%',refY:'21%',fill:color,fontSize:11,fontWeight:'bold',textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'},
      loop:{text:bubbleLoop(item),refX:'50%',refY:'47%',fill:color,fontSize:9.5,textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'},
      name:{text:item.function || '功能待定',refX:'50%',refY:'75%',fill:'#263b4b',fontSize:9,textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'},
      status:{text:STATUS_TEXT(item),refX:'50%',refY:'89%',fill:'#6b7d8c',fontSize:8.5,textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'}},
    data:{entityKind:'pid-item',entityId:item.id,kind:item.kind,streamId}};
}

function valveNode(item, pos, streamId) {
  const color = STATUS_COLOR(item);
  return {id:`pid:${item.id}`,x:pos.x,y:pos.y,width:ITEM_SIZE.valve.width,height:ITEM_SIZE.valve.height,shape:'rect',
    markup:[{tagName:'rect',selector:'hit'},{tagName:'rect',selector:'mask'},{tagName:'path',selector:'glyph'},
      {tagName:'text',selector:'name'},{tagName:'text',selector:'function'},{tagName:'text',selector:'status'}],
    attrs:{hit:{x:0,y:0,width:ITEM_SIZE.valve.width,height:ITEM_SIZE.valve.height,fill:'transparent',stroke:'none',pointerEvents:'all'},
      mask:{x:20,y:36,width:56,height:28,fill:'#fff',stroke:'none',pointerEvents:'none'},
      glyph:{d:fitPath(findSymbol(item.symbol)?.path || defaultValve.path,{x:20,y:36,width:56,height:28}),fill:'none',stroke:color,strokeWidth:2,pointerEvents:'none'},
      name:{text:item.tag || '位号待定',refX:'50%',refY:'17%',fill:'#263b4b',fontSize:10.5,textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'},
      function:{text:item.function || '功能待定',refX:'50%',refY:'80%',fill:'#6b7d8c',fontSize:9,textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'},
      status:{text:STATUS_TEXT(item),refX:'50%',refY:'93%',fill:'#6b7d8c',fontSize:8.5,textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'}},
    data:{entityKind:'pid-item',entityId:item.id,kind:item.kind,streamId}};
}

// 候选与关联物流之间的点状引线：声明绑定关系，不代表已确认的接管或信号。
function leadEdge(item, streamPoint) {
  return {id:`pid-lead:${item.id}`,source:{x:streamPoint.x,y:streamPoint.y},target:{cell:`pid:${item.id}`},zIndex:1,
    attrs:{line:{stroke:STATUS_COLOR(item),strokeWidth:1,strokeDasharray:'2 3',sourceMarker:null,targetMarker:null}},
    data:{entityKind:'pid-lead',entityId:item.id,streamId:item.stream_id}};
}

// 图例栏覆盖本图实际使用的线型与符号，并声明数据边界；候选示意需工程审核。
// 放在图面内容右下角空白处（真实 P&ID 的图例位置），不再挂在内容下方撑高图面。
function legendNode(nodes) {
  const maxX = Math.max(...nodes.map(n => n.x + n.width));
  const maxY = Math.max(...nodes.map(n => n.y + n.height));
  const lines = [
    '图例 · 候选示意（待工程核对）',
    '──────────────',
    '实线      工艺物料管线（已确认候选为蓝色实线）',
    '虚线      仪表信号候选 · 接点待核对',
    '点线      候选引线（仅声明关联物流，非接管/信号）',
    '圆气泡    仪表位号：功能字母+回路号，按 HG/T 20505 /',
    '          ISA-5.1 惯例自绘，安装位置未区分',
    '阀符号    客户图例（一）截止阀轮廓，阀型/执行器待确认',
    '编号框    管线号：介质-序号-DN-等级-隔热；未录入项待定',
    '──────────────',
    '设备符号按图例库登记；接管见绘图依据。',
    '旗帜      公用工程候选（仅声明关联，非接管）',
    '待工程审核 · 不用于施工'];
  return {id:'pid:legend',x:maxX-344-40,y:maxY-214-40,width:344,height:214,shape:'rect',
    markup:[{tagName:'rect',selector:'body'},{tagName:'text',selector:'label'}],
    attrs:{body:{fill:'#fff',stroke:'#9db2c2',strokeWidth:1,rx:2},
      label:{text:lines.join('\n'),refX:'4%',refY:'7%',fill:'#263b4b',fontSize:9.5,textAnchor:'start',textVerticalAnchor:'top'}},
    data:{entityKind:'pid-legend'}};
}

async function layoutPid(data, symbols, mapping, positions, routes, pid, baseOverride, options = {}) {
  const base = baseOverride || await layoutDiagram(data, symbols, mapping, positions, routes, options.labelOffsets || {});
  const nodes = base.nodes.map(node => ({ ...node, x: node.x * HORIZONTAL_SPACING }));
  const edges = [], placementWarnings = [];
  let remainingChecks = Number.isInteger(options.maxPlacementChecks) && options.maxPlacementChecks >= 0
    ? options.maxPlacementChecks : 250000, placementBudgetExceeded = false;
  const visible = (pid?.items || []).filter(item => item.status !== 'rejected');
  const fixed = visible.filter(item => item.position).map(item => ({...item.position,
    width:ITEM_SIZE[item.kind].width, height:ITEM_SIZE[item.kind].height}));
  if (options.avoidCandidateBoxes) for (const node of nodes) {
    const name = node.data?.entityKind === 'junction' ? node.attrs?.label?.text : null;
    if (!name) continue;
    const width = Array.from(name).reduce((sum,char)=>sum+(char.codePointAt(0)>0x2e80 ? 12 : 7),0);
    fixed.push({x:node.x-10-width,y:node.y-22,width,height:18});
  }
  if (options.avoidCandidateBoxes) for (const item of options.annotations || []) {
    if (item.kind !== 'text' || !item.position) continue;
    fixed.push(textBox(item));
  }
  const findSpace = (x, y, width, height, id, extra = []) => {
    const free = (left, top) => {
      const separated = n => {
        if (remainingChecks <= 0) { placementBudgetExceeded = true; return false; }
        remainingChecks--;
        return left + width + 12 <= n.x || n.x + n.width + 12 <= left ||
               top + height + 12 <= n.y || n.y + n.height + 12 <= top;
      };
      return nodes.every(separated) && fixed.every(separated) && extra.every(separated);
    };
    for (let ring = 0; ring <= 12; ring++) {
      for (let dy = -ring; dy <= ring; dy++) for (let dx = -ring; dx <= ring; dx++) {
        if (Math.max(Math.abs(dx), Math.abs(dy)) !== ring) continue;
        const left = x + dx * 60, top = y + dy * 60;
        if (free(left, top)) return {x:left, y:top};
        if (placementBudgetExceeded) { placementWarnings.push(id); return {x,y}; }
      }
    }
    placementWarnings.push(id);
    return {x,y};
  };
  const byId = new Map(nodes.map(n => [n.id, n]));
  for (const baseEdge of base.edges) {
    // Base vertices use PFD coordinates; keep their geometry aligned with the widened nodes.
    const edge = baseEdge.vertices
      ? {...baseEdge, vertices:baseEdge.vertices.map(point=>({...point,x:point.x*HORIZONTAL_SPACING}))}
      : baseEdge;
    const streamId = edge.data.entityId;
    const items = visible.filter(item => item.stream_id === streamId);
    edges.push(edge);
    if (!items.length) continue;
    const source = byId.get(edge.source.cell), target = byId.get(edge.target.cell);
    const endpointPoint = (node, terminal) => {
      const args = node.ports?.items?.find(p=>p.id===terminal.port)?.args;
      return {x:node.x+(Number.isFinite(args?.x)?args.x:node.width/2),
              y:node.y+(Number.isFinite(args?.y)?args.y:node.height/2)};
    };
    const sourcePoint = options.usePortMidpoint && endpointPoint(source,edge.source);
    const targetPoint = options.usePortMidpoint && endpointPoint(target,edge.target);
    const cx = options.usePortMidpoint ? (sourcePoint.x + targetPoint.x)/2 : (source.x + source.width + target.x) / 2;
    const cy = options.usePortMidpoint ? (sourcePoint.y + targetPoint.y)/2 : (source.y + source.height / 2 + target.y + target.height / 2) / 2;
    let valves=0,instruments=0;
    for (const item of items) {
      const instrument=item.kind==='instrument';
      const size=ITEM_SIZE[item.kind];
      const index=instrument?instruments++:valves++;
      // 仪表排在管线上方、阀门排在下方；同侧多个候选依次错开。
      const x=cx-size.width/2+index*(size.width+25), y=instrument?cy-size.height-34:cy+34;
      const pos=item.position || (options.avoidCandidateBoxes ? findSpace(x,y,size.width,size.height,item.id) : {x,y});
      nodes.push(instrument ? instrumentNode(item,pos,streamId) : valveNode(item,pos,streamId));
      edges.push(leadEdge(item,{x:cx,y:cy}));
    }
  }
  // P&ID 页编号框升级为管线号框：编号行 + DN/等级待定行；DN、管道等级、
  // 隔热与介质代号未提供，不虚构，格式按 HG/T 20519 组合号预留。
  // 编号框升级为双行（编号 + DN/等级待定）。水平管线沿用线上悬浮；
  // 竖直管线取消 keepGradient 旋转，框经空闲搜索放到线旁空白处，避免压住设备和文字。
  const nodeById = new Map(nodes.map(n => [n.id, n]));
  const portPoint = (node, terminal) => {
    if (!node) return null;
    const args = node.ports?.items?.find(p=>p.id===terminal.port)?.args;
    return {x:node.x+(Number.isFinite(args?.x)?args.x:node.width/2),
            y:node.y+(Number.isFinite(args?.y)?args.y:node.height/2)};
  };
  const badgeAnchor = edge => {
    const a = portPoint(nodeById.get(edge.source.cell), edge.source);
    const b = portPoint(nodeById.get(edge.target.cell), edge.target);
    if (!a || !b) return null;
    const points = [a, ...(edge.vertices||[]).map(p=>({x:p.x,y:p.y})), b];
    const segs = []; let total = 0;
    for (let i=1;i<points.length;i++){ const d=Math.hypot(points[i].x-points[i-1].x,points[i].y-points[i-1].y); segs.push(d); total+=d; }
    let remain = total/2;
    for (let i=0;i<segs.length;i++){
      if (remain <= segs[i] || i===segs.length-1){
        const k = segs[i] > 0 ? remain/segs[i] : 0;
        return {x:points[i].x+(points[i+1].x-points[i].x)*k,
                y:points[i].y+(points[i+1].y-points[i].y)*k,
                vertical:Math.abs(points[i+1].y-points[i].y) > Math.abs(points[i+1].x-points[i].x)};
      }
      remain -= segs[i];
    }
    return null;
  };
  // 管线走廊也是编号框障碍：findSpace 只认包围框，线段矩形按管宽略加膨胀。
  // 排除自身所在管线，编号框仍贴线悬浮；其余管线一律避让。
  const lineObstacles = [];
  for (const edge of edges) {
    if (edge.data?.entityKind !== 'stream') continue;
    const a = portPoint(nodeById.get(edge.source.cell), edge.source);
    const b = portPoint(nodeById.get(edge.target.cell), edge.target);
    if (!a || !b) continue;
    const points = [a, ...(edge.vertices||[]).map(p=>({x:p.x,y:p.y})), b];
    for (let i=1;i<points.length;i++) {
      const p=points[i-1], q=points[i];
      lineObstacles.push({edgeId:edge.data.entityId, x:Math.min(p.x,q.x)-2, y:Math.min(p.y,q.y)-2,
        width:Math.abs(q.x-p.x)+4, height:Math.abs(q.y-p.y)+4});
    }
  }
  // 图例经空闲搜索落位：首选内容右下角，被占时避让设备、候选与管线。
  const legend = legendNode(nodes);
  const legendSpot = findSpace(legend.x, legend.y, legend.width, legend.height, 'pid:legend', lineObstacles);
  legend.x = legendSpot.x; legend.y = legendSpot.y;
  nodes.push(legend);
  nodeById.set(legend.id, legend);
  // 公用工程候选旗帜：点线仅声明与设备的关联，不代表已确认接管；位置经空闲搜索避让。
  for (const utility of (pid?.utilities || [])) {
    const unitNode = nodeById.get(`unit:${utility.unit_id}`);
    if (!unitNode) throw new Error('公用工程候选关联的设备不存在');
    const size = {width: 92, height: 40}, color = '#0e7a5f';
    const spot = findSpace(unitNode.x + unitNode.width + 56, unitNode.y - 8, size.width, size.height,
      `utility:${utility.id}`, lineObstacles);
    nodes.push({id:`pid-util:${utility.id}`, x:spot.x, y:spot.y, width:size.width, height:size.height, shape:'rect',
      markup:[{tagName:'rect',selector:'hit'},{tagName:'rect',selector:'body'},
        {tagName:'text',selector:'code'},{tagName:'text',selector:'status'}],
      attrs:{hit:{x:0,y:0,width:size.width,height:size.height,fill:'transparent',stroke:'none',pointerEvents:'all'},
        body:{x:0,y:0,width:size.width,height:size.height,fill:'#fff',stroke:color,strokeWidth:1.4,strokeDasharray:'4 3',rx:2,pointerEvents:'none'},
        code:{text:utility.fluid_code,refX:'50%',refY:'36%',fill:color,fontSize:11,fontWeight:'bold',textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'},
        status:{text:'公用工程候选',refX:'50%',refY:'76%',fill:'#6b7d8c',fontSize:8.5,textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'}},
      data:{entityKind:'pid-utility',entityId:utility.id,unitId:utility.unit_id}});
    edges.push({id:`pid-util-lead:${utility.id}`,source:{x:unitNode.x+unitNode.width,y:unitNode.y+unitNode.height/2},
      target:{cell:`pid-util:${utility.id}`},zIndex:1,
      attrs:{line:{stroke:color,strokeWidth:1,strokeDasharray:'2 3',sourceMarker:null,targetMarker:null}},
      data:{entityKind:'pid-lead',entityId:utility.id,unitId:utility.unit_id}});
  }
  // 已录入的管线号字段（含依据）显示实际值；未录入项保持待定，不虚构。
  const lines = new Map((pid?.lines || []).map(line => [line.stream_id, line]));
  const textWidth = (s, px) => [...s].reduce((w, c) => w + (c.codePointAt(0) > 255 ? px : px * 0.55), 0);
  for (const edge of edges) {
    if (edge.data?.entityKind !== 'stream') continue;
    const badge = Array.isArray(edge.labels) ? edge.labels[1] : null;
    const tag = badge?.attrs?.label?.text;
    if (!badge || !tag) continue;
    const line = lines.get(edge.data.entityId);
    const sub = line
      ? [line.fluid_code || '介质待定', `DN${line.dn || '待定'}`, line.pipe_class || '等级待定', line.insulation || '隔热待定'].join(' · ')
      : 'DN待定 · 等级待定';
    const width = Math.max(tag.length * 8 + 12, Math.ceil(textWidth(sub, 8.5)) + 12, 88);
    badge.markup = [...badge.markup, {tagName:'text',selector:'sub'}];
    const anchor = badgeAnchor(edge);
    if (anchor && anchor.vertical) {
      const obstacles = lineObstacles.filter(o => o.edgeId !== edge.data.entityId);
      const spot = findSpace(anchor.x+8, anchor.y-17, width, 34, `badge:${edge.data.entityId}`, obstacles);
      const bx = spot.x-anchor.x, by = spot.y-anchor.y;
      badge.position = {...badge.position, offset:0, options:{keepGradient:false, ensureLegibility:false}};
      badge.attrs.body = {...badge.attrs.body, x:bx, y:by, width, height:34};
      badge.attrs.label = {...badge.attrs.label, x:bx+width/2, y:by+8.5, fontSize:10.5};
      badge.attrs.sub = {text:sub, x:bx+width/2, y:by+27, fill:'#6b7d8c', fontSize:8.5,
        textAnchor:'middle', textVerticalAnchor:'middle'};
      badge.attrs.leader = {...badge.attrs.leader, x1:0, y1:0, x2:bx, y2:by+17};
    } else {
      badge.attrs.body = {...badge.attrs.body, y:-42, height:34};
      badge.attrs.label = {...badge.attrs.label, y:-33, fontSize:10.5};
      badge.attrs.sub = {text:sub, x:0, y:-14.5, fill:'#6b7d8c', fontSize:8.5,
        textAnchor:'middle', textVerticalAnchor:'middle'};
      const body = badge.attrs.body;
      body.x = -width/2; body.width = width;
    }
  }
  const nodeIds=new Set(nodes.map(node=>node.id));
  for (const signal of (pid?.signals || []).filter(item=>item.state==='draft')) {
    const source=`pid:${signal.source_id}`,target=`pid:${signal.target_id}`;
    if (!nodeIds.has(source) || !nodeIds.has(target) || source===target) throw new Error('信号关系的候选端点不存在');
    // 信号线从源节点底边（或顶边）出入，不再穿过节点自身的气泡与文字。
    const sourceNode=nodeById.get(source), targetNode=nodeById.get(target);
    const downward=targetNode.y >= sourceNode.y;
    const sourceTerminal=Boolean(signal.details?.source_terminal),targetTerminal=Boolean(signal.details?.target_terminal);
    const terminals=sourceTerminal&&targetTerminal?'接点待核对':sourceTerminal||targetTerminal?'接点未填全':'接点待定';
    edges.push({id:`signal:${signal.id}`,source:{cell:source,magnet:'hit',anchor:{name:downward?'bottom':'top'},connectionPoint:{name:'anchor'}},
      target:{cell:target,magnet:'hit',anchor:{name:downward?'top':'bottom'},connectionPoint:{name:'anchor'}},router:{name:'manhattan'},
      attrs:{line:{stroke:'#825ba3',strokeWidth:1.4,strokeDasharray:'5 4',targetMarker:null}},
      labels:[{position:{distance:0.5,offset:-12},attrs:{label:{text:`信号草稿 · ${terminals}`,fill:'#684488',fontSize:9}}}],
      data:{entityKind:'pid-signal',entityId:signal.id}});
  }
  return { nodes, edges, ...(options.avoidCandidateBoxes ? {placementWarnings, placementBudgetExceeded} : {}) };
}

module.exports = { layoutPid, pidToPfdX, pfdToPidScale };
