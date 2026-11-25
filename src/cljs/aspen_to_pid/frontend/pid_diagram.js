/* 候选仅声明关联物流；没有明确拓扑时不绘制阀门接管或仪表控制线。 */
const { layoutDiagram } = require('./diagram.js');

// 为候选符号留出水平空间；设备坐标仍以 PFD 坐标持久化。
const HORIZONTAL_SPACING = 1.7;
const pidToPfdX = x => x / HORIZONTAL_SPACING;
const pfdToPidScale = HORIZONTAL_SPACING;

async function layoutPid(data, symbols, mapping, positions, routes, pid, baseOverride, options = {}) {
  const base = baseOverride || await layoutDiagram(data, symbols, mapping, positions, routes, options.labelOffsets || {});
  const nodes = base.nodes.map(node => ({ ...node, x: node.x * HORIZONTAL_SPACING }));
  const edges = [], placementWarnings = [];
  let remainingChecks = Number.isInteger(options.maxPlacementChecks) && options.maxPlacementChecks >= 0
    ? options.maxPlacementChecks : 250000, placementBudgetExceeded = false;
  const visible = (pid?.items || []).filter(item => item.status !== 'rejected');
  const fixed = visible.filter(item => item.position).map(item => ({...item.position,
    width:item.kind === 'instrument' ? 74 : 92, height:item.kind === 'instrument' ? 72 : 64}));
  if (options.avoidCandidateBoxes) for (const node of nodes) {
    const name = node.data?.entityKind === 'junction' ? node.attrs?.label?.text : null;
    if (!name) continue;
    const width = Array.from(name).reduce((sum,char)=>sum+(char.codePointAt(0)>0x2e80 ? 12 : 7),0);
    fixed.push({x:node.x-10-width,y:node.y-22,width,height:18});
  }
  const findSpace = (x, y, width, height, id) => {
    const free = (left, top) => {
      const separated = n => {
        if (remainingChecks <= 0) { placementBudgetExceeded = true; return false; }
        remainingChecks--;
        return left + width + 12 <= n.x || n.x + n.width + 12 <= left ||
               top + height + 12 <= n.y || n.y + n.height + 12 <= top;
      };
      return nodes.every(separated) && fixed.every(separated);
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
    const style = item => item.status === 'confirmed' ? '#2b6da8' : '#b8791f';
    let valves=0,instruments=0;
    for (const item of items) {
      const instrument=item.kind==='instrument', width=instrument?74:92, height=instrument?72:64;
      const index=instrument?instruments++:valves++;
      const x=cx-width/2+index*(width+25),y=instrument?cy-130:cy+70;
      const pos=item.position || (options.avoidCandidateBoxes ? findSpace(x,y,width,height,item.id) : {x,y});
      const name=item.tag || '位号待定';
      const status=item.status==='confirmed'?'已确认候选':item.status==='needs-review'?'待复核':'待审核';
      nodes.push({id:`pid:${item.id}`,x:pos.x,y:pos.y,width,height,shape:'rect',
        markup:[{tagName:'rect',selector:'body'},{tagName:'path',selector:'symbol'},{tagName:'text',selector:'label'}],
        attrs:{body:{fill:'#fff',stroke:style(item),strokeWidth:1,strokeDasharray:item.status==='confirmed'?'':'4 3',rx:2},
          symbol:{d:instrument?'M 37 4 a 12 12 0 1 0 0 24 a 12 12 0 1 0 0 -24':'M 30 6 L 46 22 L 30 22 Z M 62 6 L 46 22 L 62 22 Z',fill:'none',stroke:style(item),strokeWidth:1.5},
          label:{text:`${name} · ${status}\n关联物流 ${streamId}`,fill:'#263b4b',fontSize:9,refX:'50%',refY:'70%',textAnchor:'middle',textVerticalAnchor:'middle'}},
        data:{entityKind:'pid-item',entityId:item.id,kind:item.kind,streamId}});
    }
  }
  const nodeIds=new Set(nodes.map(node=>node.id));
  for (const signal of (pid?.signals || []).filter(item=>item.state==='draft')) {
    const source=`pid:${signal.source_id}`,target=`pid:${signal.target_id}`;
    if (!nodeIds.has(source) || !nodeIds.has(target) || source===target) throw new Error('信号关系的候选端点不存在');
    const sourceTerminal=Boolean(signal.details?.source_terminal),targetTerminal=Boolean(signal.details?.target_terminal);
    const terminals=sourceTerminal&&targetTerminal?'接点待核对':sourceTerminal||targetTerminal?'接点未填全':'接点待定';
    edges.push({id:`signal:${signal.id}`,source:{cell:source},target:{cell:target},router:{name:'manhattan'},
      attrs:{line:{stroke:'#825ba3',strokeWidth:1.4,strokeDasharray:'5 4',targetMarker:null}},
      labels:[{position:{distance:0.5,offset:-12},attrs:{label:{text:`信号草稿 · ${terminals}`,fill:'#684488',fontSize:9}}}],
      data:{entityKind:'pid-signal',entityId:signal.id}});
  }
  return { nodes, edges, ...(options.avoidCandidateBoxes ? {placementWarnings, placementBudgetExceeded} : {}) };
}

module.exports = { layoutPid, pidToPfdX, pfdToPidScale };
