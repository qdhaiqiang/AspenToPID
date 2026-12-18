const {tripValves} = require('./distillation-interlocks.js');
/* 候选仅声明关联物流；没有明确拓扑时不绘制阀门接管或仪表控制线。 */
const { layoutDiagram } = require('./diagram.js');
const { findSymbol, fitPath, defaultValve, actuatorGlyph } = require('./pfd-control-layer.js');
const { textBox } = require('./drawing-tools.js');
const inlineControls = require('./pid-inline-controls.js');
const equipmentAnchor = require('./equipment-control-anchor.js');
const {customerVectorPrimitives} = require('./customer-vector.js');
const {vectorFitting,vectorTransform} = require('./utility-symbols.js');
const {utilitySignalRouter} = require('./pid-signal-router.js');
const orientation = require('./boundary-orientation.js');
const relief = require('./pid-relief.js');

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
      letters:{text:bubbleLetters(item),refX:'50%',refY:'21%',fill:color,fontSize:15,fontWeight:'bold',textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'},
      loop:{text:bubbleLoop(item),refX:'50%',refY:'47%',fill:color,fontSize:15,textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'},
      name:{text:item.function || '功能待定',refX:'50%',refY:'75%',fill:'#263b4b',fontSize:15,textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'},
      status:{text:STATUS_TEXT(item),refX:'50%',refY:'89%',fill:'#6b7d8c',fontSize:15,textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'}},
    data:{entityKind:'pid-item',entityId:item.id,kind:item.kind,streamId}};
}

function valveNode(item, pos, streamId, controlled=false) {
  const color = STATUS_COLOR(item);
  const vector=vectorFitting(item), primitives=vector ? customerVectorPrimitives(vector,color) : [];
  return {id:`pid:${item.id}`,x:pos.x,y:pos.y,width:ITEM_SIZE.valve.width,height:ITEM_SIZE.valve.height,shape:'rect',
    markup:[{tagName:'rect',selector:'hit'},{tagName:'rect',selector:'mask'},{tagName:'path',selector:'glyph'},{tagName:'path',selector:'actuator'},
      ...primitives.map((p,i)=>({tagName:p.tagName,selector:`vector${i}`})),
      {tagName:'text',selector:'name'},{tagName:'text',selector:'function'},{tagName:'text',selector:'status'}],
    attrs:{hit:{x:0,y:0,width:ITEM_SIZE.valve.width,height:ITEM_SIZE.valve.height,fill:'transparent',stroke:'none',pointerEvents:'all'},
      mask:vector ? {x:36,y:38,width:24,height:24,fill:'#fff',stroke:'none',pointerEvents:'none'}
                  : {x:20,y:36,width:56,height:28,fill:'#fff',stroke:'none',pointerEvents:'none'},
      glyph:{d:vector?'':fitPath(findSymbol(item.symbol)?.path || defaultValve.path,{x:20,y:36,width:56,height:28}),fill:'none',stroke:color,strokeWidth:2,pointerEvents:'none'},
      actuator:{d:controlled ? actuatorGlyph(false,true).replace(/(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)/g,(_,x,y)=>`${Number(x)+20},${Number(y)+20}`) : '',fill:'none',stroke:color,strokeWidth:2,pointerEvents:'none'},
      ...Object.fromEntries(primitives.map((p,i)=>[`vector${i}`,{...p.attrs,transform:vectorTransform(false)}])),
      name:{text:item.tag || '位号待定',refX:'50%',refY:'17%',fill:'#263b4b',fontSize:15,textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'},
      function:{text:item.function || '功能待定',refX:'50%',refY:'80%',fill:'#6b7d8c',fontSize:15,textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'},
      status:{text:STATUS_TEXT(item),refX:'50%',refY:'93%',fill:'#6b7d8c',fontSize:15,textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'}},
    data:{entityKind:'pid-item',entityId:item.id,kind:item.kind,streamId,...(vector?{customerVector:vector}: {})}};
}

// 候选与关联物流之间的点状引线：声明绑定关系，不代表已确认的接管或信号。
function leadEdge(item, streamPoint, pos) {
  const target={cell:`pid:${item.id}`};
  if (item.kind==='instrument') {
    target.magnet='hit';
    target.anchor=inlineControls.bubbleLeadAnchor(pos,streamPoint);
    target.connectionPoint={name:'anchor'};
  }
  return {id:`pid-lead:${item.id}`,source:{x:streamPoint.x,y:streamPoint.y},target,zIndex:1,
    attrs:{line:{stroke:STATUS_COLOR(item),strokeWidth:1,strokeDasharray:'2 3',sourceMarker:null,targetMarker:null}},
    data:{entityKind:'pid-lead',entityId:item.id,streamId:item.stream_id}};
}

// 图例栏覆盖本图实际使用的线型与符号，并声明数据边界；候选示意需工程审核。
// 放在图面内容右下角空白处（真实 P&ID 的图例位置），不再挂在内容下方撑高图面。
function legendNode(nodes, hasUtilityPipes=false, hasRelief=false) {
  const maxX = Math.max(...nodes.map(n => n.x + n.width));
  const maxY = Math.max(...nodes.map(n => n.y + n.height));
  const lines = [
    '图例 · 候选示意（待工程核对）',
    '──────────────',
    '实线      工艺物料管线（已确认候选为蓝色实线）',
    '虚线      仪表信号候选 · 接点待核对',
    '点线      候选引线（关联设备或物流，非确认接管）',
    '圆气泡    仪表位号：功能字母+回路号，按 HG/T 20505 /',
    '          ISA-5.1 惯例自绘，安装位置未区分',
    '阀符号    客户图例（一）截止阀轮廓，阀型/执行器待确认',
    '编号框    管线号：介质-序号-DN-等级-隔热；未录入项待定',
    '──────────────',
    '设备符号按图例库登记；接管见绘图依据。',
    hasUtilityPipes ? '绿色实线  公用工程接管候选（待工程核对）' : '旗帜      公用工程候选（仅声明关联，非接管）',
    ...(hasRelief ? ['橙色实线  安全阀泄放候选；接管、去向及参数待核对'] : []),
    '待工程审核 · 不用于施工'];
  return {id:'pid:legend',x:maxX-448-40,y:maxY-(hasRelief?304:282)-40,width:448,height:hasRelief?304:282,shape:'rect',
    markup:[{tagName:'rect',selector:'body'},{tagName:'text',selector:'label'}],
    attrs:{body:{fill:'#fff',stroke:'#9db2c2',strokeWidth:1,rx:2},
      label:{text:lines.join('\n'),lineHeight:'1.25em',refX:'4%',refY:'6%',fill:'#263b4b',fontSize:15,textAnchor:'start',textVerticalAnchor:'top'}},
    data:{entityKind:'pid-legend'}};
}

// The PFD arrow uses 11 px labels. Make room for 15 px P&ID labels without
// moving the centreline or the inlet/outlet of the off-page connector.
function pidBoundary(node) {
  const {material,destination,scope,symbol}=node.attrs || {};
  if(node.data?.entityKind!=='boundary' || !material || !destination || !scope || !symbol) return node;
  function wrap(text) {
    return String(text).replace(/\n/g,'').match(/.{1,9}/gu) || [''];
  }
  const name=wrap(material.text),location=wrap(destination.text),area=wrap(scope.text);
  const upper=location.length*18+4, lower=area.length*18+4;
  // Keep the stored CAD origin and extents. Long labels may extend above the
  // transparent routing box and are measured separately by print preflight.
  const mid=node.height/2;
  const top=mid-upper, left=destination.refX===85;
  const label=(attr,lines,y)=>({...attr,text:lines.join('\n'),lineHeight:'1.2em',refY:y});
  return {...node,
    data:{...node.data,boundaryTop:top,boundaryMid:mid,boundaryLower:lower},
    attrs:{...node.attrs,symbol:{...symbol,d:orientation.path(top,mid,left,lower)},
      material:label(material,name,top-2-name.length*9),
      destination:label(destination,location,mid-upper/2),
      scope:label(scope,area,mid+lower/2)}};
}

async function layoutPid(data, symbols, mapping, positions, routes, pid, baseOverride, options = {}) {
  const base = baseOverride || await layoutDiagram(data, symbols, mapping, positions, routes, options.labelOffsets || {});
  const nodes = base.nodes.map(node => ({ ...node, x: node.x * HORIZONTAL_SPACING })).map(pidBoundary);
  const edges = [], placementWarnings = [];
  let remainingChecks = Number.isInteger(options.maxPlacementChecks) && options.maxPlacementChecks >= 0
    ? options.maxPlacementChecks : 250000, placementBudgetExceeded = false;
  const visible = (pid?.items || []).filter(item => item.status !== 'rejected');
  const inlineIds=visible.filter(inlineControls.inline).map(item=>`pid:${item.id}`);
  const controlled = new Set([...tripValves(pid),...(pid?.signals || []).filter(signal=>signal.state==='draft').map(signal=>signal.target_id)]);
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
  const findSpace = (x, y, width, height, id, extra = [], gap = 12, minimumX = -Infinity, maximumX = Infinity) => {
    const free = (left, top) => {
      if (left < minimumX || left + width > maximumX) return false;
      const separated = (n, clearance=gap) => {
        if (remainingChecks <= 0) { placementBudgetExceeded = true; return false; }
        remainingChecks--;
        return left + width + clearance <= n.x || n.x + n.width + clearance <= left ||
               top + height + clearance <= n.y || n.y + n.height + clearance <= top;
      };
      return nodes.every(n=>separated(n)) && fixed.every(n=>separated(n)) && extra.every(n=>separated(n,12));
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
    let edge = baseEdge.vertices
      ? {...baseEdge, vertices:baseEdge.vertices.map(point=>({...point,x:point.x*HORIZONTAL_SPACING}))}
      : baseEdge;
    // X6 defaults multiline SVG text to 1em spacing. The actual glyph box is
    // taller, and the CAD export preserves each line as editable TEXT: use a
    // real line gap in both renderers before collision-aware placement.
    if (edge.labels?.[0]?.attrs?.label?.text?.includes('\n')) {
      const first=edge.labels[0];
      edge={...edge,labels:[{...first,attrs:{...first.attrs,label:{...first.attrs.label,lineHeight:'2em'}}},...edge.labels.slice(1)]};
    }
    // CAD-accepted P&ID bends are exact geometry. The normal router preserves
    // them; jumper rendering is still regenerated from actual crossings.
    if (Array.isArray(edge.vertices) && data.drawing_rules?.pid_cad_route_streams?.includes(edge.data.entityId))
      edge={...edge,router:{name:'normal'}};
    if (edge.router?.name==='manhattan' && inlineIds.length)
      edge={...edge,router:{...edge.router,args:{...edge.router.args,excludeNodes:[...(edge.router.args?.excludeNodes || []),...inlineIds]}}};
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
      const unit = item.equipment_anchor && byId.get(`unit:${item.equipment_anchor.unit_id}`);
      const placement = item.equipment_anchor && !item.position && equipmentAnchor.placement(unit,item.equipment_anchor);
      if (item.equipment_anchor && !item.position && !placement) throw new Error(`设备测点无法定位：${item.id}`);
      const pos=placement ? {x:placement.point.x-38,y:placement.point.y-32}
        : item.position || (options.avoidCandidateBoxes ? findSpace(x,y,size.width,size.height,item.id) : {x,y});
      const node=instrument ? instrumentNode(item,pos,streamId) : valveNode(item,pos,streamId,controlled.has(item.id));
      const anchored=options.inlineAnchors && inlineControls.inline(item);
      if(anchored) {
        node.data.inlineAnchor=!!item.pfd_anchor;
        node.data.equipmentAnchor=!!item.equipment_anchor;
        node.data.controlled=controlled.has(item.id);
        if(instrument) { node.attrs.name.text=''; node.attrs.status.text=''; }
        else { node.attrs.name.text=item.tag || ''; node.attrs.name.refX='100%'; node.attrs.name.refY='28%';
          node.attrs.name.textAnchor='start'; node.attrs.function.text=''; node.attrs.status.text=''; }
      }
      nodes.push(node);
      if(!anchored || instrument) {
        const lead=leadEdge(item,placement?.base || {x:cx,y:cy},pos);
        if (placement) lead.data.unitId=item.equipment_anchor.unit_id;
        edges.push(lead);
      }
    }
  }
  // P&ID 页编号框升级为管线号框：编号行 + DN/等级待定行；DN、管道等级、
  // 隔热与介质代号未提供，不虚构，格式按 HG/T 20519 组合号预留。
  // 编号框升级为双行（编号 + DN/等级待定）；实际避让在渲染后按路线进行。
  const nodeById = new Map(nodes.map(n => [n.id, n]));
  const portPoint = (node, terminal) => {
    if (!node) return null;
    const args = node.ports?.items?.find(p=>p.id===terminal.port)?.args;
    return {x:node.x+(Number.isFinite(args?.x)?args.x:node.width/2),
            y:node.y+(Number.isFinite(args?.y)?args.y:node.height/2)};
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
  const legend = legendNode(nodes,(pid?.utilities || []).some(u=>u.kind!=='relief' && u.direction && u.tap &&
    equipmentAnchor.outlinePoint(nodeById.get(`unit:${u.unit_id}`),u.tap)),(pid?.utilities || []).some(u=>u.kind==='relief'));
  const legendSpot = findSpace(legend.x, legend.y, legend.width, legend.height, 'pid:legend', lineObstacles, 88);
  legend.x = legendSpot.x; legend.y = legendSpot.y;
  nodes.push(legend);
  nodeById.set(legend.id, legend);
  // 公用工程候选旗帜：点线仅声明与设备的关联，不代表已确认接管；位置经空闲搜索避让。
  // A relief valve has a fixed equipment-relative location. Reserve its
  // footprint before searching for free positions for movable utility flags.
  const utilities = [...(pid?.utilities || [])].sort((a,b)=>Number(b.kind==='relief')-Number(a.kind==='relief'));
  for (const utility of utilities) {
    const unitNode = nodeById.get(`unit:${utility.unit_id}`);
    if (!unitNode) throw new Error('公用工程候选关联的设备不存在');
    if (utility.kind==='relief') {
      const candidate=relief.layoutRelief(utility,unitNode,findSpace);
      for(const node of candidate.nodes) {nodes.push(node);nodeById.set(node.id,node);}
      edges.push(...candidate.edges);
      if(candidate.missingTap)placementWarnings.push(`泄放候选 ${utility.id}：无法在设备指定方位可靠定位接管，请调整接点并核对图例`);
      continue;
    }
    const size = {width: 100, height: 44}, color = '#0e7a5f';
    const gap=utility.direction ? 85 : 12;
    const leftSide=utility.direction && utility.tap?.side==='left';
    const minX=utility.direction && !leftSide ? unitNode.x+unitNode.width+gap : -Infinity;
    const maxX=leftSide ? unitNode.x-gap : Infinity;
    const fittingCount=visible.filter(item=>item.stream_id===`utility:${utility.id}`).length;
    const distance=utility.direction ? 180+Math.max(0,fittingCount-1)*105 : 56;
    const preferredX=leftSide ? unitNode.x-size.width-distance : unitNode.x+unitNode.width+distance;
    const candidateTap=utility.direction && utility.tap ? equipmentAnchor.outlinePoint(unitNode,utility.tap) : null;
    // Reserve the inside of a U-shaped process loop for its service flag.
    // On the low product cooler take the supply below the incoming elbow.
    let lane, turns;
    if (!utility.position && candidateTap && options.inlineAnchors) {
      const {x,y}=candidateTap;
      const process=edges.filter(e=>e.data?.entityKind==='stream');
      const incoming=process.find(e=>e.target.cell===unitNode.id);
      const inlet=incoming && portPoint(nodeById.get(incoming.target.cell),incoming.target);
      const upstream=incoming && portPoint(nodeById.get(incoming.source.cell),incoming.source);
      const outlet=process.find(e=>e.source.cell===unitNode.id);
      const next=outlet && nodeById.get(outlet.target.cell);
      if (leftSide && utility.direction==='return' && inlet && inlet.y<y && upstream?.y>y && x-upstream.x>265) {
        lane={x:x-281,y:y+42};
        turns=[{x:x-162,y},{x:x-162,y:lane.y+size.height/2}];
      } else if (!leftSide && utility.direction==='return' && inlet && upstream?.x>x+370 && inlet.y>y) {
        lane={x:x+149,y:y-186};
        turns=[{x:x+326,y},{x:x+326,y:lane.y+size.height/2}];
      } else if (leftSide && utility.direction==='supply' && inlet && upstream?.y>inlet.y && inlet.y<y && upstream.x<x-700) {
        lane={x:preferredX-282,y:upstream.y+138-size.height/2};
        turns=[{x:unitNode.x-12,y:lane.y+size.height/2},{x:unitNode.x-12,y}];
      } else if (!leftSide && utility.direction==='return' && next?.data?.entityKind==='unit' && next.x-x>380 && inlet && y<inlet.y) {
        lane={x:x+210,y:y-size.height/2};
      }
    }
    const spot = utility.position || lane || findSpace(preferredX, candidateTap ? candidateTap.y-size.height/2 : unitNode.y-8, size.width, size.height,
      `utility:${utility.id}`, lineObstacles, gap, minX, maxX);
    const unresolved=Boolean(utility.direction && utility.tap && !candidateTap);
    nodes.push({id:`pid-util:${utility.id}`, x:spot.x, y:spot.y, width:size.width, height:size.height, shape:'rect',
      markup:[{tagName:'rect',selector:'hit'},{tagName:'rect',selector:'body'},
        {tagName:'text',selector:'code'},{tagName:'text',selector:'status'}],
      attrs:{hit:{x:0,y:0,width:size.width,height:size.height,fill:'transparent',stroke:'none',pointerEvents:'all'},
        body:{x:0,y:0,width:size.width,height:size.height,fill:'#fff',stroke:color,strokeWidth:1.4,strokeDasharray:'4 3',rx:2,pointerEvents:'none'},
        code:{text:utility.fluid_code,refX:'50%',refY:'30%',fill:color,fontSize:15,fontWeight:'bold',textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'},
        status:{text:unresolved?'接管图例待核对':utility.direction ? (utility.direction==='supply'?'供给 · 待确认':'返回 · 待确认') : '公用工程候选',refX:'50%',refY:'74%',fill:'#6b7d8c',fontSize:15,textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'}},
      data:{entityKind:'pid-utility',entityId:utility.id,unitId:utility.unit_id}});
    if (candidateTap) {
      const point=candidateTap;
      const boundary={cell:`pid-util:${utility.id}`};
      // Relative anchor follows the equipment during dragging; it is only a
      // proposed graphical tap and must not be interpreted as a verified nozzle.
      const tap={cell:unitNode.id,anchor:{name:'center',args:{dx:point.x-unitNode.x-unitNode.width/2,
        dy:point.y-unitNode.y-unitNode.height/2}},connectionPoint:{name:'anchor'}};
      edges.push({id:`pid-util-pipe:${utility.id}`,
        source:utility.direction==='supply'?boundary:tap,target:utility.direction==='supply'?tap:boundary,zIndex:1,
        ...(turns ? {vertices:turns,router:{name:'normal'}} : {router:{name:'manhattan',args:utility.direction==='supply' ? {step:50,endDirections:[utility.tap.side],excludeNodes:inlineIds}
                                                                        : {step:50,startDirections:[utility.tap.side],excludeNodes:inlineIds}}}),
        connector:{name:'jumpover',args:{size:6,type:'arc'}},
        attrs:{line:{stroke:color,strokeWidth:1.5,
          sourceMarker:null,targetMarker:{name:'classic',size:7}}},
        data:{entityKind:'pid-utility-pipe',entityId:utility.id,unitId:utility.unit_id}});
    } else {
      // Unsupported symbol geometry cannot identify a nozzle. Keep the page
      // visible with an explicitly unresolved association, not a fabricated tap.
      if (unresolved) placementWarnings.push(`公用工程 ${utility.id}：图例轮廓不支持接管定位`);
      edges.push({id:`pid-util-lead:${utility.id}`,source:{x:unitNode.x+unitNode.width,y:unitNode.y+unitNode.height/2},
        target:{cell:`pid-util:${utility.id}`},zIndex:1,
        attrs:{line:{stroke:color,strokeWidth:1,strokeDasharray:'2 3',sourceMarker:null,targetMarker:null}},
        data:{entityKind:'pid-lead',entityId:utility.id,unitId:utility.unit_id}});
    }
    // Utility fittings are ordinary editable P&ID items, but their anchor is a
    // utility pipe rather than an Aspen material stream.
    for (const item of visible.filter(item=>item.stream_id===`utility:${utility.id}`)) {
      if (!candidateTap) {
        placementWarnings.push(`公用工程对象 ${item.id}：接管图例待核对`);
        continue;
      }
      const instrument=item.kind==='instrument';
      const node=instrument ? instrumentNode(item,item.position || spot,item.stream_id)
                            : valveNode(item,item.position || spot,item.stream_id,controlled.has(item.id));
      const anchored=options.inlineAnchors && inlineControls.inline(item);
      if (anchored) {
        node.data.inlineAnchor=!!item.pfd_anchor;node.data.controlled=controlled.has(item.id);
        if (instrument) {node.attrs.name.text='';node.attrs.status.text='';}
        else {node.attrs.name.text=item.tag || '';node.attrs.name.refX=48;node.attrs.name.refY=9;
          node.attrs.name.textAnchor='middle';node.attrs.function.text='';node.attrs.status.text='';}
      }
      nodes.push(node);nodeById.set(node.id,node);
      if (!anchored || instrument) edges.push(leadEdge(item,{x:spot.x+size.width/2,y:spot.y+size.height/2},spot));
    }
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
    const sub = line ? [line.fluid_code, line.dn && 'DN'+line.dn+(line.basis?.startsWith('水力初估。')?'*':''), line.pipe_class, line.insulation].filter(Boolean).join(' · ') : '';
    if (!sub) {
      badge.position = {...badge.position,options:{keepGradient:false,ensureLegibility:false}};
      continue;
    }
    const width = Math.max(tag.length * 10 + 12, Math.ceil(textWidth(sub, 15)) + 12, 88);
    badge.markup = [...badge.markup, {tagName:'text',selector:'sub'}];
    // Actual X6 routing can change the local line direction after this layout.
    // Keep the text horizontal in every case; the live label arranger chooses
    // the final side and distance using the rendered route.
    badge.position = {...badge.position, offset:0, options:{keepGradient:false, ensureLegibility:false}};
    badge.attrs.body = {...badge.attrs.body, x:-width/2, y:-59, width, height:51};
    badge.attrs.label = {...badge.attrs.label, x:0, y:-46, fontSize:15};
    badge.attrs.sub = {text:sub, x:0, y:-20, fill:'#6b7d8c', fontSize:15,
      textAnchor:'middle', textVerticalAnchor:'middle'};
    badge.attrs.leader = {...badge.attrs.leader, x1:0, y1:0, x2:0, y2:-8};
  }
  const itemsById = new Map(visible.map(item=>[item.id,item]));
  const nodeIds=new Set(nodes.map(node=>node.id));
  for (const signal of (pid?.signals || []).filter(item=>item.state==='draft')) {
    const source=`pid:${signal.source_id}`,target=`pid:${signal.target_id}`;
    if (!nodeIds.has(source) || !nodeIds.has(target)) {
      const missing=[signal.source_id,signal.target_id].filter(id=>!nodeIds.has(`pid:${id}`));
      if (missing.every(id=>visible.some(item=>item.id===id && item.stream_id?.startsWith('utility:')))) {
        placementWarnings.push(`信号 ${signal.id}：公用工程接管待核对`);continue;
      }
      throw new Error('信号关系的候选端点不存在');
    }
    if(source===target) throw new Error('信号关系的候选端点不存在');
    // 信号线从源节点底边（或顶边）出入，不再穿过节点自身的气泡与文字。
    const sourceNode=nodeById.get(source), targetNode=nodeById.get(target);
    const downward=targetNode.y >= sourceNode.y;
    const sourceTerminal=Boolean(signal.details?.source_terminal),targetTerminal=Boolean(signal.details?.target_terminal);
    const terminals=sourceTerminal&&targetTerminal?'接点待核对':sourceTerminal||targetTerminal?'接点未填全':'接点待定';
    const loopTags = [itemsById.get(signal.source_id)?.tag,itemsById.get(signal.target_id)?.tag].filter(Boolean);
    const caption = loopTags.length === 2 ? loopTags.join(' → ') : '信号草稿 · '+terminals;
    const sourceAnchor=(sourceNode.data.inlineAnchor || sourceNode.data.equipmentAnchor) && sourceNode.data.kind==='instrument' ? {name:'top',args:{dy:58}} : {name:downward?'bottom':'top'};
    const targetAnchor=targetNode.data.inlineAnchor && targetNode.data.kind==='valve' ? {name:'top',args:{dy:20}} : {name:downward?'top':'bottom'};
    edges.push({id:`signal:${signal.id}`,source:{cell:source,magnet:'hit',anchor:sourceAnchor,connectionPoint:{name:'anchor'}},
      target:{cell:target,magnet:'hit',anchor:targetAnchor,connectionPoint:{name:'anchor'}},
      router:utilitySignalRouter,
      connector:{name:'jumpover',args:{size:6,type:'arc'}},
      attrs:{line:{stroke:'#825ba3',strokeWidth:1.4,strokeDasharray:'5 4',targetMarker:{name:'classic',size:7}}},
      labels:[{position:{distance:0.5,offset:-22},attrs:{label:{text:caption,fill:'#684488',fontSize:15}}}],
      data:{entityKind:'pid-signal',entityId:signal.id}});
  }
  // Keep the PFD's typography independent. 15 graph units at 752/6247 mm
  // give about 5.1 pt in the combined A1 overview before splitting sheets.
  for (const node of nodes) {
    node.attrs = {...node.attrs};
    for (const [name, attr] of Object.entries(node.attrs)) {
      if (attr.fontSize < 15) node.attrs[name] = {...attr, fontSize:15};
    }
  }
  for (const edge of edges) if (edge.labels) {
    edge.labels = edge.labels.map(label => {
      const text=label.attrs?.label;
      return text?.fontSize < 15 ? {...label,attrs:{...label.attrs,label:{...text,fontSize:15}}} : label;
    });
  }
  return { nodes, edges, ...(options.avoidCandidateBoxes ? {placementWarnings, placementBudgetExceeded} : {}) };
}

module.exports = { layoutPid, pidToPfdX, pfdToPidScale, vectorFitting, vectorTransform };
