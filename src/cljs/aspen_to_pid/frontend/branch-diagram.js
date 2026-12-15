/* Read-only candidate rendering. Topology must come from explicit endpoints; never infer a connection from line crossings. */
const {layoutDiagram} = require('./diagram.js');
const ID = /^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$/;
function graphInput(model) {
  if (model?.schema_version !== '0.3.0' || !Array.isArray(model.units) || !Array.isArray(model.junctions) || !Array.isArray(model.streams))
    throw new Error('支路预览模型格式无效');
  const allUnique = (items, label) => {
    const seen = new Set();
    for (const item of items) {
      if (!ID.test(item?.id || '') || seen.has(item.id.toLowerCase())) throw new Error(`${label} ID 无效或存在大小写歧义`);
      seen.add(item.id.toLowerCase());
    }
  };
  allUnique(model.units, '设备'); allUnique(model.junctions, '连接点'); allUnique(model.streams, '物流');
  for (const node of [...model.units, ...model.junctions]) {
    if (!Array.isArray(node.ports) || !node.ports.length || node.ports.length > 40) throw new Error('端口列表无效');
    allUnique(node.ports, '端口');
    if (node.ports.some(p => !['in','out'].includes(p.direction))) throw new Error('端口方向无效');
  }
  const units = new Map(model.units.map(n => [n.id,n]));
  const junctions = new Map(model.junctions.map(n => [n.id,n]));
  const reserved = new Set(model.units.map(n => n.id.toLowerCase()));
  const ids = new Map(); let sequence = 0;
  for (const junction of model.junctions) {
    let id; do { id = `candidate-junction-${++sequence}`; } while (reserved.has(id.toLowerCase()));
    reserved.add(id.toLowerCase()); ids.set(junction.id,id);
  }
  const used = new Set();
  function endpoint(value, direction) {
    if (value == null) return null;
    if (typeof value !== 'object' || Array.isArray(value)) throw new Error('端点无效');
    const keys = Object.keys(value).sort().join(',');
    const kind = keys === 'port_id,unit_id' ? 'unit_id' : keys === 'junction_id,port_id' ? 'junction_id' : null;
    const id = kind && value[kind], owner = (kind === 'unit_id' ? units : junctions).get(id);
    const port = owner?.ports.find(p => p.id === value.port_id);
    if (!kind || !port || port.direction !== direction) throw new Error('端点不存在或方向不匹配');
    const key = `${kind}/${id}/${value.port_id}`;
    if (used.has(key)) throw new Error('端口已被其他物流占用');
    used.add(key);
    return {unit_id:kind === 'junction_id' ? ids.get(id) : id,port_id:value.port_id};
  }
  const streams = model.streams.map(stream => {
    if (!Object.hasOwn(stream,'from') || !Object.hasOwn(stream,'to') || (stream.from == null && stream.to == null))
      throw new Error('物流端点无效');
    return {...stream,from:endpoint(stream.from,'out'),to:endpoint(stream.to,'in')};
  });
  return {ids, streams};
}

async function layoutBranchPreview(model, symbols, mapping, positions = {}, routes = {}, labelOffsets = {}, junctionPositions = {}) {
  const {ids,streams} = graphInput(model);
  const types = new Set(Object.keys(mapping)); let suffix=0, type;
  do { type=`branch-preview-type-${++suffix}`; } while (types.has(type));
  const symbolIds = new Set(symbols.map(s => s.id)); let symbolId;
  do { symbolId=`branch-preview-symbol-${++suffix}`; } while (symbolIds.has(symbolId));
  const virtualUnits = model.junctions.map(junction => ({id:ids.get(junction.id),name:junction.name,type,
    ports:junction.ports.map(p => ({id:p.id,direction:p.direction,side:p.direction === 'in'?'left':'right'}))}));
  const virtualPositions={...positions};
  for(const junction of model.junctions) {
    const position=junctionPositions[junction.id];
    if(position) {
      if(!Number.isFinite(position.x) || !Number.isFinite(position.y) || Math.abs(position.x)>1000000 || Math.abs(position.y)>1000000)
        throw new Error('连接点坐标无效');
      virtualPositions[`unit:${ids.get(junction.id)}`]={x:position.x-66,y:position.y-31};
    }
  }
  const drawing = await layoutDiagram({...model,units:[...model.units,...virtualUnits],streams},
    [...symbols,{id:symbolId,kind:type,name:'连接点预览',shape:'rect',color:'#ffffff'}], {...mapping,[type]:symbolId},
    virtualPositions, routes, labelOffsets);
  const byVirtual = new Map(model.junctions.map(j => [ids.get(j.id),j]));
  const portMaps = new Map();
  drawing.nodes = drawing.nodes.map(node => {
    const junction = byVirtual.get(node.data?.entityId);
    if (!junction || node.data?.entityKind !== 'unit') return node;
    const newId=`junction:${junction.id}`, portMap=new Map();
    const ports=junction.ports.map(p => {
      const from=`port:${ids.get(junction.id)}:${p.id}`, to=`junction-port:${junction.id}:${p.id}`;
      portMap.set(from,to); return {id:to,group:'center',args:{x:6,y:6}};
    });
    portMaps.set(node.id,{id:newId,ports:portMap});
    return {id:newId,x:node.x+66,y:node.y+31,width:12,height:12,shape:'circle',zIndex:10,
      attrs:{body:{fill:'#334c65',stroke:'#334c65'},label:{text:junction.name,fill:'#263b4b',fontSize:12,refX:-10,refY:-10,textAnchor:'end',textVerticalAnchor:'middle'}},
      ports:{groups:{center:{position:'absolute',attrs:{circle:{r:0,magnet:false}}}},items:ports},
      data:{entityKind:'junction',entityId:junction.id,name:junction.name}};
  });
  const translate = terminal => {
    const target=portMaps.get(terminal.cell);
    return target ? {cell:target.id,port:target.ports.get(terminal.port)} : terminal;
  };
  drawing.edges=drawing.edges.map(edge=>{
    const sourceIsJunction=portMaps.has(edge.source.cell), targetIsJunction=portMaps.has(edge.target.cell);
    const router=edge.router?.args ? {...edge.router,args:{...edge.router.args}} : edge.router;
    // A logical in/out direction does not establish a physical side of a junction.
    if(sourceIsJunction && router?.args) delete router.args.startDirections;
    if(targetIsJunction && router?.args) delete router.args.endDirections;
    return {...edge,router,source:translate(edge.source),target:translate(edge.target)};
  });
  // Off-page outlets on a branch should not be placed beyond unrelated equipment by the generic layered layout.
  // This chooses diagram positions only; it never changes a stream endpoint or process data.
  const nodeById=new Map(drawing.nodes.map(node=>[node.id,node]));
  const pending=model.streams.filter(s=>s.from?.junction_id && s.to === null);
  for (const stream of pending) {
    const junction=nodeById.get(`junction:${stream.from.junction_id}`), boundary=nodeById.get(`boundary:out:${stream.id}`);
    if (!junction || !boundary) throw new Error('支路图面缺少连接点或界外节点');
    if (Object.hasOwn(positions,boundary.id)) continue;
    const free=(x,y)=>drawing.nodes.every(n=>n===boundary || x+boundary.width+25<=n.x || n.x+n.width+25<=x ||
                                             y+boundary.height+25<=n.y || n.y+n.height+25<=y);
    let position=null;
    for(let row=0;row<40 && !position;row++) for(const column of [0,1,-1,2,-2,3,-3]) {
      // Reserve a clear vertical leg for an inline valve and its caption.
      const x=junction.x+86+column*(boundary.width+45), y=junction.y+350+row*80;
      if(free(x,y)){position={x,y};break;}
    }
    if(position) {
      Object.assign(boundary,position);
      const branch=drawing.edges.find(e=>e.id==='stream:'+stream.id);
      if(branch?.router?.args && !branch.vertices?.length)
        branch.router.args.startDirections=['bottom'];
    }
  }
  return drawing;
}
module.exports={graphInput,layoutBranchPreview};
