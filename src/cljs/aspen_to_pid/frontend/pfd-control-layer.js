const {tripValves} = require('./distillation-interlocks.js');
/* Actual PFD objects: their identity and signals live in pid, not in annotations. */
const {pointAt,project} = require('./pfd-control-model.js');
const equipmentAnchor = require('./equipment-control-anchor.js');
const customerSymbols = require('./customer-symbols.js');
const customerValve = customerSymbols.symbols.find(s=>s.file===1&&s.name==='截止阀');
const customerActuator = customerSymbols.symbols.find(s=>s.file===2&&s.name==='其他执行机构');
if(!customerValve || !customerActuator || !customerValve.path.includes('M 14.00,8.00 L 14.00,66.00')) throw Error('客户阀门图例不可用');

// Scale the customer's actual symbol paths. The generic actuator denotes only
// a proposed control relation; it does not specify an actuator type.
function symbolPath(path, map, vertical) {
  return path.replace(/(-?\d+(?:\.\d+)?),(-?\d+(?:\.\d+)?)/g,(_,x,y)=>{
    let [px,py]=map(Number(x),Number(y));
    if(vertical)[px,py]=[56-py,px];
    return `${px.toFixed(2)},${py.toFixed(2)}`;
  });
}
// Fit any customer symbol path into a box, preserving aspect ratio and centering.
function fitPath(path, box) {
  const nums=(path.match(/-?\d+(?:\.\d+)?/g)||[]).map(Number);
  if(nums.length<4 || nums.length%2!==0) return path;
  let minX=Infinity,minY=Infinity,maxX=-Infinity,maxY=-Infinity;
  for(let i=0;i+1<nums.length;i+=2){
    const x=nums[i],y=nums[i+1];
    if(!Number.isFinite(x)||!Number.isFinite(y))return path;
    if(x<minX)minX=x;if(x>maxX)maxX=x;if(y<minY)minY=y;if(y>maxY)maxY=y;
  }
  const w=maxX-minX,h=maxY-minY;
  if(w<=0||h<=0)return path;
  const scale=Math.min(box.width/w,box.height/h);
  const ox=box.x+(box.width-w*scale)/2,oy=box.y+(box.height-h*scale)/2;
  return symbolPath(path,(x,y)=>[ox+(x-minX)*scale,oy+(y-minY)*scale],false);
}
function findSymbol(ref) {
  if(!ref || !Number.isInteger(ref.file) || typeof ref.name!=='string')return null;
  return customerSymbols.symbols.find(s=>s.file===ref.file&&s.name===ref.name)||null;
}
function valveGlyph(vertical,symbol) {
  const fitted=fitPath((symbol&&symbol.path)||customerValve.path,{x:4,y:16,width:48,height:24});
  return vertical?symbolPath(fitted,(x,y)=>[x,y],true):fitted;
}
function instrumentGlyph(symbol) {
  return symbol?fitPath(symbol.path,{x:3,y:3,width:30,height:30}):'M 18 3 A 15 15 0 1 1 17.999 3';
}
function actuatorGlyph(vertical,controlled) {
  return controlled?symbolPath(customerActuator.path,(x,y)=>[28+(x-72)*8/29,16+(y-66)*8/29],vertical):'';
}

function routePoints(graph, streamId) {
  const edgeId=streamId?.startsWith('utility:') ? `pid-util-pipe:${streamId.slice(8)}` : `stream:${streamId}`;
  const edge=graph.getCellById(edgeId),view=edge&&graph.findViewByCell(edge);
  if(!view || !Array.isArray(view.routePoints))return null;
  const points=[view.sourcePoint,...view.routePoints,view.targetPoint];
  return points.every(p=>p&&Number.isFinite(p.x)&&Number.isFinite(p.y))?points.map(p=>({x:p.x,y:p.y})):null;
}
function controlNode(item, controlled=false) {
  const instrument=item.kind==='instrument', color=item.status==='confirmed'?'#286392':'#a66e24';
  const label=`${item.tag || item.function} · ${item.status==='confirmed'?'已确认':'待确认'}`;
  const size=instrument?36:56, symbol=findSymbol(item.symbol);
  return {id:`pfd-control:${item.id}`,shape:'rect',x:0,y:0,width:size,height:size,zIndex:6,
    markup:[{tagName:'rect',selector:'hit'},{tagName:'rect',selector:'mask'},{tagName:'path',selector:'glyph'},
      {tagName:'path',selector:'actuator'},{tagName:'text',selector:'code'},{tagName:'text',selector:'label'}],
    attrs:{hit:{x:0,y:0,width:size,height:size,fill:'transparent',stroke:'none',pointerEvents:'all'},
      mask:{x:instrument?3:4,y:instrument?3:16,width:instrument?30:48,height:instrument?30:24,
        fill:'#fff',stroke:'none',rx:instrument?15:0,ry:instrument?15:0,pointerEvents:'none'},
      glyph:{d:instrument?instrumentGlyph(symbol):valveGlyph(false,symbol),
        fill:'none',stroke:color,strokeWidth:instrument?1.8:2.2,pointerEvents:'none'},
      actuator:{d:instrument?'':actuatorGlyph(false,controlled),fill:'none',stroke:color,strokeWidth:2.2,pointerEvents:'none'},
      code:{text:instrument?(item.symbol_code || '?'):'',x:0,y:0,fill:color,fontSize:10,
        textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'},
      label:{text:label,x:instrument?(item.equipment_anchor?0:18):0,y:instrument?(item.equipment_anchor?.dy<0?-30:30):36,fill:'#60451f',fontSize:10,textAnchor:'middle',textVerticalAnchor:'middle',pointerEvents:'none'}},
    data:{entityKind:'pfd-control',entityId:item.id,kind:item.kind,streamId:item.stream_id,status:item.status,
      name:item.function,anchor:item.pfd_anchor,equipmentAnchor:item.equipment_anchor||null,controlled,symbol:item.symbol||null}};
}
function symbolKey(ref) { return ref&&Number.isInteger(ref.file)&&typeof ref.name==='string'?`${ref.file}:${ref.name}`:''; }
function valveOrientation(graph,node,angle) {
  const vertical=Math.abs(Math.sin(angle*Math.PI/180))>Math.SQRT1_2;
  const data=node.getData()||{};
  if(data.vertical!==vertical || data.geometryControlled!==data.controlled || data.renderedSymbol!==symbolKey(data.symbol)){
    const symbol=findSymbol(data.symbol);
    node.attr('glyph/d',valveGlyph(vertical,symbol));
    node.attr('actuator/d',actuatorGlyph(vertical,data.controlled));
    node.attr('label/x',vertical?35:0);node.attr('label/y',vertical?0:36);
    node.attr('label/textAnchor',vertical?'start':'middle');
    node.attr('mask/x',vertical?16:4);node.attr('mask/y',vertical?4:16);
    node.attr('mask/width',vertical?24:48);node.attr('mask/height',vertical?48:24);
    node.setData({...data,vertical,geometryControlled:data.controlled,renderedSymbol:symbolKey(data.symbol)},{silent:true});
  }
  for(const edge of graph.getEdges()){
    const target=edge.getTarget();
    if(edge.getData()?.entityKind==='pfd-signal' && target.cell===node.id){
      const side=vertical?'right':'top';
      if(target.anchor?.name!==side || target.connectionPoint?.name!=='anchor')
        edge.setTarget({...target,anchor:{name:side},connectionPoint:{name:'anchor'}},{pfdControlSync:true});
    }
  }
}
function install(graph,options={}) {
  let pid=null,frame=0,disposed=false,dragging=null,settled=false;
  const activeItems=()=>Array.isArray(pid?.items)?pid.items.filter(x=>!x.stream_id?.startsWith('utility:')&&(x.pfd_anchor||x.equipment_anchor)&&x.status!=='rejected'):[];
  const schedule=()=>{if(!disposed&&!frame)frame=requestAnimationFrame(refresh);};
  function refresh(){
    frame=0;if(disposed)return;
    let ready=true;
    for(const item of activeItems()){
      const node=graph.getCellById(`pfd-control:${item.id}`),points=item.pfd_anchor&&routePoints(graph,item.stream_id);
      const unit=item.equipment_anchor&&graph.getCellById(`unit:${item.equipment_anchor.unit_id}`);
      const at=item.equipment_anchor ? equipmentAnchor.placement(unit,item.equipment_anchor)
        : points&&pointAt(points,item.pfd_anchor.distance,item.pfd_anchor.offset);
      if(!node||!at){ready=false;continue;}
      if(dragging?.id!==item.id){const p=node.getPosition(),size=node.getSize(),x=at.point.x-size.width/2,y=at.point.y-size.height/2;
        if(Math.abs(p.x-x)>0.05||Math.abs(p.y-y)>0.05)node.position(x,y,{pfdControlSync:true});}
      if(item.kind==='valve')valveOrientation(graph,node,at.angle);
      const lead=graph.getCellById(`pfd-lead:${item.id}`);
      // Leave a pipe instrument perpendicular to its measurement lead.
      if(lead && item.pfd_anchor){
        const directions=Math.abs(Math.sin(at.angle*Math.PI/180))>Math.SQRT1_2?['top','bottom']:['left','right'];
        for(const signal of graph.getOutgoingEdges(node)||[]){
          if(signal.getData()?.entityKind!=='pfd-signal')continue;
          const router=signal.getRouter();
          if(router?.name==='manhattan' && router.args.startDirections?.[0]!==directions[0])
            signal.setRouter({...router,args:{...router.args,startDirections:directions}});
        }
      }
      if(lead&&item.equipment_anchor){
        const dx=at.base.x-at.point.x,dy=at.base.y-at.point.y,length=Math.hypot(dx,dy);
        if(length>15){
          const args={dx:15*dx/length,dy:15*dy/length};
          const old=lead.getTarget().anchor?.args;
          if(!old||Math.abs(old.dx-args.dx)>.01||Math.abs(old.dy-args.dy)>.01)
            lead.setTarget({cell:node.id,anchor:{name:'center',args},connectionPoint:{name:'anchor'}},{pfdControlSync:true});
        }
      }
      if(lead){const source=lead.getSource();if(Math.abs((source.x??Infinity)-at.base.x)>0.05||Math.abs((source.y??Infinity)-at.base.y)>0.05)
        lead.setSource(at.base,{pfdControlSync:true});}
    }
    if(options.afterRefresh)options.afterRefresh();
    if(ready&&!settled){settled=true;if(options.onSettled)options.onSettled();}
  }
  function sync(next){
    pid=next||null;settled=false;
    const unavailable=activeItems().find(item=>item.equipment_anchor &&
      graph.getCellById(`unit:${item.equipment_anchor.unit_id}`) &&
      !equipmentAnchor.placement(graph.getCellById(`unit:${item.equipment_anchor.unit_id}`),item.equipment_anchor));
    if(unavailable && options.error) options.error(`设备仪表 ${unavailable.id} 的图例轮廓无法定位测点，请更换可用图例`);
    const valid=activeItems().filter(item=>item.equipment_anchor
      ? !!equipmentAnchor.placement(graph.getCellById(`unit:${item.equipment_anchor.unit_id}`),item.equipment_anchor)
      : !!graph.getCellById(`stream:${item.stream_id}`));
    const ids=new Set(valid.map(x=>x.id));
    const byId=new Map(valid.map(item=>[item.id,item]));
    const signals=(pid?.signals||[]).filter(s=>s.state==='draft'&&ids.has(s.source_id)&&ids.has(s.target_id));
    const signalIds=new Map(signals.map(s=>[s.id,s]));
    const controlledIds=new Set([...tripValves(pid),...signals.map(s=>s.target_id)]);
    // Keep surviving nodes and edges in place. Removing the node while X6 is
    // completing a drag leaves its old view on the canvas as a duplicate.
    for(const edge of graph.getEdges()){
      const data=edge.getData()||{};
      if(data.entityKind==='pfd-lead' && (!byId.has(data.entityId)||byId.get(data.entityId).kind!=='instrument'))edge.remove();
      if(data.entityKind==='pfd-signal'){
        const s=signalIds.get(data.entityId);
        if(!s||edge.getSource().cell!==`pfd-control:${s.source_id}`||edge.getTarget().cell!==`pfd-control:${s.target_id}`)edge.remove();
      }
    }
    for(const node of graph.getNodes()){
      const data=node.getData()||{};
      if(data.entityKind==='pfd-control' && (!byId.has(data.entityId)||byId.get(data.entityId).kind!==data.kind))node.remove();
    }
    for(const item of valid){
      const desired=controlNode(item,controlledIds.has(item.id));let node=graph.getCellById(desired.id);
      if(!node){node=graph.addNode(desired);continue;}
      node.setData({...node.getData(),...desired.data},{silent:true});
      for(const [key,value] of [['label/text',desired.attrs.label.text],...(item.kind==='instrument'?[['label/x',desired.attrs.label.x],['label/y',desired.attrs.label.y]]:[]),['code/text',desired.attrs.code.text],
                                 ['glyph/stroke',desired.attrs.glyph.stroke],['actuator/stroke',desired.attrs.actuator.stroke],['code/fill',desired.attrs.code.fill]])
        if(node.attr(key)!==value)node.attr(key,value);
      if(item.kind==='instrument'&&node.attr('glyph/d')!==desired.attrs.glyph.d)node.attr('glyph/d',desired.attrs.glyph.d);
    }
    for(const item of valid.filter(item=>item.kind==='instrument')){
      let edge=graph.getCellById(`pfd-lead:${item.id}`);
      if(!edge)edge=graph.addEdge({id:`pfd-lead:${item.id}`,source:{x:0,y:0},target:{cell:`pfd-control:${item.id}`},zIndex:2,
        attrs:{line:{stroke:'#a66e24',strokeWidth:1.2,strokeDasharray:item.equipment_anchor?'none':'3 3',sourceMarker:null,targetMarker:null}},
        data:{entityKind:'pfd-lead',entityId:item.id,streamId:item.stream_id,unitId:item.equipment_anchor?.unit_id||null}});
      else edge.setData({...edge.getData(),streamId:item.stream_id,unitId:item.equipment_anchor?.unit_id||null},{silent:true});
    }
    for(const signal of signals)if(!graph.getCellById(`pfd-signal:${signal.id}`))
      graph.addEdge({id:`pfd-signal:${signal.id}`,source:{cell:`pfd-control:${signal.source_id}`},target:{cell:`pfd-control:${signal.target_id}`},zIndex:4,
        router:{name:'manhattan',args:{padding:5,step:10,excludeNodes:valid.map(x=>`pfd-control:${x.id}`)}},
        attrs:{line:{stroke:'#825ba3',strokeWidth:1.5,strokeDasharray:'6 4',sourceMarker:null,targetMarker:{name:'classic',size:7}}},
        data:{entityKind:'pfd-signal',entityId:signal.id,name:'控制关系候选'}});
    if(options.afterSync)options.afterSync();
    schedule();
  }
  function begin({node,e}) {
    if(options.readonly || node.getData()?.entityKind!=='pfd-control')return;
    const item=activeItems().find(x=>x.id===node.getData().entityId);
    if(!item)return;
    const position=node.getPosition(),origin=graph.localToClient(0,0),unit=graph.localToClient(1,1);
    dragging={id:item.id,item:structuredClone(item),context:options.start?.(item.id,item),position,
      screen:{x:e?.clientX,y:e?.clientY},scale:{x:unit.x-origin.x,y:unit.y-origin.y}};
  }
  function end({node,e}) {
    if(!dragging||node.getData()?.entityKind!=='pfd-control'||node.getData().entityId!==dragging.id)return;
    const session=dragging;dragging=null;
    let pos=node.getPosition();
    // A resize/fit during the gesture can change X6's screen transform. Base
    // the completed drag on the pointer delta and scale captured at mouse down.
    if([e?.clientX,e?.clientY,session.screen.x,session.screen.y,session.scale.x,session.scale.y].every(Number.isFinite)
       && Math.abs(session.scale.x)>1e-6 && Math.abs(session.scale.y)>1e-6)
      pos={x:session.position.x+(e.clientX-session.screen.x)/session.scale.x,
        y:session.position.y+(e.clientY-session.screen.y)/session.scale.y};
    const size=node.getSize();
    const at={x:pos.x+size.width/2,y:pos.y+size.height/2};
    const points=session.item.pfd_anchor&&routePoints(graph,session.item.stream_id);
    const anchor=session.item.equipment_anchor
      ? equipmentAnchor.project(graph.getCellById(`unit:${session.item.equipment_anchor.unit_id}`),session.item.equipment_anchor,at)
      : points&&project(points,at,session.item.kind);
    if(anchor&&options.move){
      options.move(session.id,anchor,session.context);
      // X6 may finish its own node translation after emitting node:moved.
      // Resync from the committed model on the next frame so the visible
      // position is exactly the one that will be restored from the version.
      if(options.current)requestAnimationFrame(()=>{if(!disposed)sync(options.current());});
    }
    else if(options.error)options.error('无法读取关联管线，请重试');
    schedule();
  }
  function cancelClick({node}) {
    const current=dragging;
    if(current&&node.getData()?.entityId===current.id)queueMicrotask(()=>{if(dragging===current){dragging=null;schedule();}});
  }
  const moved=({node})=>{if(node.getData()?.entityKind!=='pfd-control')schedule();};
  const edgeChanged=({edge})=>{if(edge.getData()?.entityKind==='stream')schedule();};
  graph.on('node:change:position',moved);graph.on('edge:change:vertices',edgeChanged);
  graph.on('edge:change:source',edgeChanged);graph.on('edge:change:target',edgeChanged);
  graph.on('node:mousedown',begin);graph.on('node:mouseup',cancelClick);graph.on('node:moved',end);graph.on('render:done',schedule);
  graph.on('aspen:layer-restored',schedule);
  return {sync,refresh:schedule,isDragging:()=>!!dragging,routes:(ids)=>Object.fromEntries((ids||[]).map(id=>[id,routePoints(graph,id)])),
    dispose:()=>{disposed=true;if(frame)cancelAnimationFrame(frame);graph.off('node:change:position',moved);
      graph.off('edge:change:vertices',edgeChanged);graph.off('edge:change:source',edgeChanged);graph.off('edge:change:target',edgeChanged);
      graph.off('node:mousedown',begin);graph.off('node:mouseup',cancelClick);graph.off('node:moved',end);graph.off('render:done',schedule);graph.off('aspen:layer-restored',schedule);}};
}
module.exports={install,routePoints,controlNode,valveGlyph,instrumentGlyph,actuatorGlyph,findSymbol,fitPath,defaultValve:customerValve};
