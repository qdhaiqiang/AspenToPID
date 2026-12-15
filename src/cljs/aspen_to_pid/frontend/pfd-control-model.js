/* PFD control objects share identities and signal history with P&ID candidates. */
const candidateBasis = '用户授权的典型连续精馏候选；对象、测点、阀型及控制关系待工程确认';
const markerIds = [
  'candidate-feed-valve','candidate-feed-valve-label','candidate-feed-instrument','candidate-feed-instrument-label','candidate-feed-signal',
  'candidate-reflux-valve','candidate-reflux-valve-label','candidate-reflux-instrument','candidate-reflux-instrument-label','candidate-reflux-signal',
  'candidate-drum-instrument','candidate-drum-instrument-label','candidate-drum-signal',
  'candidate-pressure-instrument','candidate-pressure-instrument-label','candidate-pressure-signal'
];
const definitions = [
  {id:'feed-valve',kind:'valve',stream_id:'FEED',function:'进料阀',distance:0.3227,offset:0,legacy:'candidate-feed-valve'},
  {id:'feed-fic',kind:'instrument',stream_id:'FEED',function:'进料流量控制',symbol_code:'FIC',distance:0.16,offset:-145,legacy:'candidate-feed-instrument'},
  {id:'reflux-valve',kind:'valve',stream_id:'CAND-REFLUX',function:'回流阀',distance:0.35,offset:0,legacy:'candidate-reflux-valve'},
  {id:'reflux-fic',kind:'instrument',stream_id:'CAND-REFLUX',function:'回流流量控制',symbol_code:'FIC',distance:0.10,offset:170,legacy:'candidate-reflux-instrument'},
  {id:'drum-lic',kind:'instrument',stream_id:'DIST',function:'回流罐液位测点',symbol_code:'LIC',distance:0.22,offset:-90,legacy:'candidate-drum-instrument'},
  {id:'overhead-pic',kind:'instrument',stream_id:'CAND-OVERHEAD',function:'塔顶压力测点',symbol_code:'PIC',distance:0.24,offset:80,legacy:'candidate-pressure-instrument'},
  {id:'dist-valve',kind:'valve',stream_id:'DIST',function:'塔顶产品阀',distance:0.59,offset:0},
  {id:'bottom-valve',kind:'valve',stream_id:'BOTTOM',function:'塔底产品阀',distance:0.65,offset:0}
];

function segments(points) {
  if (!Array.isArray(points) || points.length < 2) return [];
  let start=0;
  return points.slice(1).flatMap((b,i)=>{
    const a=points[i], dx=b.x-a.x, dy=b.y-a.y, length=Math.hypot(dx,dy);
    if (![a.x,a.y,b.x,b.y,length].every(Number.isFinite) || length < 1e-8) return [];
    const segment={a,b,dx,dy,length,start};start+=length;return [segment];
  });
}
function pointAt(points, distance, offset=0) {
  const parts=segments(points);if (!parts.length || !Number.isFinite(distance) || !Number.isFinite(offset)) return null;
  const total=parts.at(-1).start+parts.at(-1).length;
  const along=Math.max(0,Math.min(1,distance))*total;
  const s=parts.find(p=>along<=p.start+p.length) || parts.at(-1);
  const t=Math.max(0,Math.min(1,(along-s.start)/s.length));
  const base={x:s.a.x+t*s.dx,y:s.a.y+t*s.dy};
  return {base,point:{x:base.x-offset*s.dy/s.length,y:base.y+offset*s.dx/s.length},
    angle:Math.atan2(s.dy,s.dx)*180/Math.PI};
}
function project(points, point, kind) {
  const parts=segments(points);if(!parts.length || !Number.isFinite(point?.x) || !Number.isFinite(point?.y))return null;
  const total=parts.at(-1).start+parts.at(-1).length;
  let best=null;
  for(const [index,s] of parts.entries()){
    const t=Math.max(0,Math.min(1,((point.x-s.a.x)*s.dx+(point.y-s.a.y)*s.dy)/(s.length*s.length)));
    const x=s.a.x+t*s.dx,y=s.a.y+t*s.dy,d=Math.hypot(point.x-x,point.y-y);
    if(!best || d<best.d){
      // At a bend an exact arc-length belongs to two different normals. Keep
      // the selected projection slightly inside its segment so that serializing
      // and reopening cannot flip the offset to the other side of the corner.
      const inset=Math.min(s.length/4,Math.max(0.01,total*2e-8));
      const along=Math.max(index===0?0:inset,Math.min(s.length-(index===parts.length-1?0:inset),t*s.length));
      best={d,distance:(s.start+along)/total,
        offset:kind==='valve'?0:Math.max(-1000,Math.min(1000,((point.x-x)*(-s.dy)+(point.y-y)*s.dx)/s.length))};
    }
  }
  return {distance:Math.round(best.distance*1e9)/1e9,offset:Math.round(best.offset*100)/100};
}
function newItem(def, equipmentUnit) {
  return {id:def.id,kind:def.kind,stream_id:def.stream_id,function:def.function,tag:null,status:'proposed',reviewer:null,
    note:candidateBasis,position:null,
    ...(equipmentUnit && def.id==='drum-lic'
      ? {equipment_anchor:{unit_id:equipmentUnit,side:'left',fraction:0.5,dx:-115,dy:-60}}
      : {pfd_anchor:{distance:def.distance,offset:def.offset}}),
    ...(def.symbol_code?{symbol_code:def.symbol_code}:{})};
}
function createCandidatePid(sourceVersion=1, bindings={}) {
  if(!Number.isInteger(sourceVersion)||sourceVersion<1) throw Error('候选基线版本无效');
  const streams={FEED:bindings.feed || 'FEED', DIST:bindings.distillate || 'DIST', BOTTOM:bindings.bottoms || 'BOTTOM',
    'CAND-REFLUX':bindings.reflux || 'CAND-REFLUX', 'CAND-OVERHEAD':bindings.overhead || 'CAND-OVERHEAD'};
  const relation=(id,source_id,target_id)=>({id,source_id,target_id,basis:candidateBasis,state:'draft',withdrawal_basis:null});
  const equipmentUnit=bindings.legacyDrumOnStream ? null : (bindings.drum || 'CAND-REFLUX-DRUM');
  return {schema_version:'0.2.0',source_version:sourceVersion,items:definitions.map(def=>newItem({...def,stream_id:streams[def.stream_id] || def.stream_id},equipmentUnit)),
    signals:[relation('feed-flow-control','feed-fic','feed-valve'),relation('reflux-flow-control','reflux-fic','reflux-valve'),
      ...(equipmentUnit ? [relation('drum-level-control','drum-lic','dist-valve')] : [])]};
}
// These are proposed external circuits, separate from Aspen material streams.
// No utility temperatures, pressure, sizing, relief or nozzle design is inferred.
function addTypicalUtilities(pid, bindings) {
  if (!bindings?.condenser || !bindings?.reboiler || bindings.condenser === bindings.reboiler) return pid;
  const basis = '用户授权的典型连续精馏候选；介质、设备接管、位置和管线均待工程核对，非 Aspen 计算值';
  const utility = (id,fluid_code,unit_id,direction,side,fraction) => ({id,fluid_code,unit_id,basis,position:null,
    direction,tap:{side,fraction}});
  const relief = (id,unit_id,fraction) => ({...utility(id,'PSV',unit_id,'return','top',fraction),kind:'relief',
    valve_offset:{x:-130,y:-180},tag:null,basis:'用户授权的典型连续精馏泄放候选；保护对象、接管、排放去向、整定压力及排量均待工程确认'});
  const control = (id,stream_id,description,distance) => ({id,kind:'valve',stream_id:`utility:${stream_id}`,
    function:description,tag:null,status:'proposed',reviewer:null,note:basis,position:null,pfd_anchor:{distance,offset:0}});
  const utilityItems=[
    control('cws-isolation-in','candidate-cws','冷却水入口隔离阀',0.2),
    control('cws-control','candidate-cws','冷却水调节阀',0.5),
    control('cws-isolation-out','candidate-cws','冷却水调节阀后隔离阀',0.8),
    control('cwr-isolation','candidate-cwr','冷却水返回隔离阀',0.5),
    control('steam-isolation-in','candidate-steam','蒸汽入口隔离阀',0.2),
    control('steam-control','candidate-steam','蒸汽调节阀',0.5),
    control('steam-isolation-out','candidate-steam','蒸汽调节阀后隔离阀',0.8),
    control('condensate-isolation','candidate-condensate','冷凝水疏水阀前隔离阀',0.2),
    {...control('condensate-trap','candidate-condensate','蒸汽疏水阀候选',0.5),symbol:{file:1,name:'蒸汽疏水阀'}},
    control('condensate-isolation-out','candidate-condensate','冷凝水疏水阀后隔离阀',0.8)
  ];
  const bottom = pid.items.find(item=>item.id==='bottom-valve')?.stream_id;
  const temperature = bottom && {id:'bottom-tic',kind:'instrument',stream_id:bottom,function:'塔底温度控制候选',symbol_code:'TIC',
    tag:null,status:'proposed',reviewer:null,note:basis,position:null,pfd_anchor:{distance:0.2,offset:130}};
  const level = bottom && bindings.column && {id:'bottom-lic',kind:'instrument',stream_id:bottom,
    function:'塔釜液位控制候选',symbol_code:'LIC',tag:null,status:'proposed',reviewer:null,
    note:`${basis}；塔釜液位测点和产品阀控制关系均待核对`,position:null,
    equipment_anchor:{unit_id:bindings.column,side:bindings.levelOutsideLoop?'right':'left',fraction:0.85,dx:bindings.levelOutsideLoop?292:-130,dy:bindings.bottomLevelDy ?? (bindings.levelOutsideLoop?-42:20)}};
  const relation=(id,source_id,target_id)=>({id,source_id,target_id,basis,state:'draft',withdrawal_basis:null});
  const result = {...pid,schema_version:'0.4.0',lines:[],
    items:[...pid.items,...utilityItems,...(temperature?[temperature]:[]),...(level?[level]:[])],
    signals:[...pid.signals,relation('overhead-pressure-control','overhead-pic','cws-control'),
      ...(temperature?[relation('bottom-temperature-control','bottom-tic','steam-control')]:[]),
      ...(level?[relation('bottom-level-control','bottom-lic','bottom-valve')]:[])],utilities:[
    utility('candidate-cws','CWS',bindings.condenser,'supply','left',0.75),
    utility('candidate-cwr','CWR',bindings.condenser,'return','right',0.25),
    utility('candidate-steam','STM',bindings.reboiler,'supply','left',0.25),
    utility('candidate-condensate','COND',bindings.reboiler,'return','right',0.60),
    ...(bindings.column?[relief('candidate-column-relief',bindings.column,.35)]:[]),
    ...(bindings.drum && bindings.drum!==bindings.column?[relief('candidate-drum-relief',bindings.drum,.2)]:[])
  ]};
  // Service is supplied by the candidate scheme. A generic heat exchanger
  // alone does not establish the heating medium or the controlled outlet.
  const loops = [
    ['feed-fic','feed-valve','F',101], ['reflux-fic','reflux-valve','F',203],
    ['drum-lic','dist-valve','L',202], ['overhead-pic','cws-control','P',201],
    ['bottom-tic',bindings.steamFlowCascade ? null : 'steam-control','T',103], ['bottom-lic','bottom-valve','L',104]
  ];
  if (bindings.steamFlowCascade && temperature) {
    const cascadeBasis='甲醇水模拟工艺参照客户精馏图拟设再沸蒸汽串级，温度主调节器给出流量设定值，流量副调节器调节蒸汽阀。测量范围、信号及整定待审核。';
    const flow={...temperature,id:'steam-fic',function:'再沸蒸汽流量副调节器',symbol_code:'FIC',
      stream_id:'utility:candidate-steam',pfd_anchor:{distance:.62,offset:-110},note:cascadeBasis};
    result.items.push(flow);
    const master=result.signals.find(signal=>signal.id==='bottom-temperature-control');
    master.target_id=flow.id;
    master.basis=cascadeBasis;
    master.details={signal_type:'串级远程设定值',source_terminal:'OUT',target_terminal:'RSP',basis:cascadeBasis};
    result.signals.push({...relation('reboiler-steam-flow-control',flow.id,'steam-control'),basis:cascadeBasis});
    loops.push([flow.id,'steam-control','F',105]);
  }
  for (const service of bindings.exchangers || []) {
    const {key, unit, outlet, heated, label, loop} = service;
    const supply = key+'-supply', ret = key+'-return', valve = key+'-control', instrument = key+'-tic';
    result.utilities.push(utility(supply,heated?'STM':'CWS',unit,'supply','left',heated ? .25 : .75),
      utility(ret,heated?'COND':'CWR',unit,'return','right',heated ? .60 : .25));
    result.items.push(control(key+'-supply-isolation',supply,label+'供给隔离阀',.22),
      control(valve,supply,label+'调节阀',.60),control(key+'-return-isolation',ret,label+'返回隔离阀',heated ? .72 : .5),
      {id:instrument,kind:'instrument',stream_id:outlet,function:label+'出口温度控制',symbol_code:'TIC',
        tag:null,status:'proposed',reviewer:null,note:basis,position:null,pfd_anchor:{distance:.64,offset:heated ? -150 : 226}});
    if (heated) result.items.push({...control(key+'-trap',ret,label+'凝液疏水阀',.35),symbol:{file:1,name:'蒸汽疏水阀'}});
    result.signals.push(relation(key+'-temperature-control',instrument,valve));
    loops.push([instrument,valve,'T',loop]);
  }
  const existing=new Set([...(bindings.reservedTags || []),...result.items.map(i=>i.tag)].filter(Boolean).map(t=>t.toUpperCase()));
  const byId=new Map(result.items.map(i=>[i.id,i]));
  function assignGroup(pairs, firstNumber) {
    const pending=pairs.filter(([object])=>object && !object.tag);
    let n=firstNumber;
    while(pending.some(([,code])=>existing.has(code+'-'+n))) n++;
    for(const [object,code] of pending){
      object.tag=code+'-'+n;
      existing.add(object.tag);
      const field=object.kind==='relief'?'basis':'note';
      object[field]+='；位号按本图候选回路编号，待审核';
    }
  }
  for(const [sensor,valve,variable,number] of loops)
    assignGroup([[byId.get(sensor),variable+'IC'],[byId.get(valve),variable+'V']],number);
  let next=1101;
  for(const item of result.items.filter(i=>i.kind==='valve' && !i.tag))
    assignGroup([[item,item.symbol?.name==='蒸汽疏水阀'?'ST':'HV']],next++);
  let nextRelief=101;
  for(const item of result.utilities.filter(i=>i.kind==='relief')) assignGroup([[item,'PSV']],nextRelief++);
  return result;
}
function legacyCenter(annotation) {
  if(annotation?.kind!=='polyline' || !Array.isArray(annotation.points) || annotation.points.length<2) return null;
  const xs=annotation.points.map(p=>p.x),ys=annotation.points.map(p=>p.y);
  if(![...xs,...ys].every(Number.isFinite))return null;
  return {x:(Math.min(...xs)+Math.max(...xs))/2,y:(Math.min(...ys)+Math.max(...ys))/2};
}
function upgradeLegacy(model, annotations, sourceVersion, routesById) {
  if(!model?.provenance?.notes?.includes('典型连续精馏候选（待确认）') || !Array.isArray(annotations))
    throw Error('当前图纸不是可升级的连续精馏候选');
  // Legacy annotations retain their historical pipe association; never silently
  // reinterpret a hand-positioned mark as a verified equipment tap.
  const byId=new Map(annotations.map(a=>[a.id,a])),pid=createCandidatePid(sourceVersion,{legacyDrumOnStream:true});
  for(const def of definitions.filter(def=>def.legacy)){
    const legacy=byId.get(def.legacy),center=legacyCenter(legacy),anchor=center && project(routesById[def.stream_id],center,def.kind);
    if(!anchor)throw Error(`无法读取 ${def.legacy} 或关联管线，请保留原图并重新打开后重试`);
    const item=pid.items.find(x=>x.id===def.id);item.pfd_anchor=anchor;
    // Retain a user's annotation note instead of silently discarding it.
    if(legacy.note) item.note=`${candidateBasis}；原图批注：${legacy.note}`.slice(0,500);
    const label=byId.get(`${def.legacy}-label`);
    if(label?.kind==='text' && typeof label.text==='string') item.note=`${item.note}；原图文字：${label.text}`.slice(0,500);
  }
  for(const [instrumentId,valveId] of [['feed-fic','feed-valve'],['reflux-fic','reflux-valve']]){
    const instrument=pid.items.find(i=>i.id===instrumentId),valve=pid.items.find(i=>i.id===valveId);
    if(Math.abs(instrument.pfd_anchor.distance-valve.pfd_anchor.distance)<0.08){
      instrument.pfd_anchor.distance=Math.max(0.05,valve.pfd_anchor.distance-0.16);
      instrument.note=`${instrument.note}；测点位置为便于绘图的候选，待复核`.slice(0,500);
    }
    if(Math.abs(instrument.pfd_anchor.offset)<80){
      const sign=Math.sign(instrument.pfd_anchor.offset) || Math.sign(definitions.find(d=>d.id===instrumentId).offset);
      instrument.pfd_anchor.offset=80*sign;
      instrument.note=`${instrument.note}；为避免图面遮挡调整仪表位置，待复核`.slice(0,500);
    }
  }
  const selected=new Set(markerIds);
  return {pid,annotations:annotations.filter(a=>!selected.has(a.id))};
}
module.exports={candidateBasis,definitions,markerIds,segments,pointAt,project,createCandidatePid,addTypicalUtilities,upgradeLegacy};
