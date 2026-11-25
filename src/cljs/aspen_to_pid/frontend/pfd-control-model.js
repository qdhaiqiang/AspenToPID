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
  {id:'feed-fic',kind:'instrument',stream_id:'FEED',function:'进料流量控制',symbol_code:'FIC',distance:0.16,offset:-85,legacy:'candidate-feed-instrument'},
  {id:'reflux-valve',kind:'valve',stream_id:'CAND-REFLUX',function:'回流阀',distance:0.7256,offset:0,legacy:'candidate-reflux-valve'},
  {id:'reflux-fic',kind:'instrument',stream_id:'CAND-REFLUX',function:'回流流量控制',symbol_code:'FIC',distance:0.56,offset:80,legacy:'candidate-reflux-instrument'},
  {id:'drum-lic',kind:'instrument',stream_id:'DIST',function:'回流罐液位测点',symbol_code:'LIC',distance:0.3303,offset:30,legacy:'candidate-drum-instrument'},
  {id:'overhead-pic',kind:'instrument',stream_id:'CAND-OVERHEAD',function:'塔顶压力测点',symbol_code:'PIC',distance:0.3558,offset:118,legacy:'candidate-pressure-instrument'},
  {id:'dist-valve',kind:'valve',stream_id:'DIST',function:'塔顶产品阀',distance:0.65,offset:0},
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
function newItem(def) {
  return {id:def.id,kind:def.kind,stream_id:def.stream_id,function:def.function,tag:null,status:'proposed',reviewer:null,
    note:candidateBasis,position:null,pfd_anchor:{distance:def.distance,offset:def.offset},
    ...(def.symbol_code?{symbol_code:def.symbol_code}:{})};
}
function createCandidatePid(sourceVersion=1) {
  if(!Number.isInteger(sourceVersion)||sourceVersion<1) throw Error('候选基线版本无效');
  const relation=(id,source_id,target_id)=>({id,source_id,target_id,basis:candidateBasis,state:'draft',withdrawal_basis:null});
  return {schema_version:'0.2.0',source_version:sourceVersion,items:definitions.map(newItem),
    signals:[relation('feed-flow-control','feed-fic','feed-valve'),relation('reflux-flow-control','reflux-fic','reflux-valve')]};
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
  const byId=new Map(annotations.map(a=>[a.id,a])),pid=createCandidatePid(sourceVersion);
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
module.exports={candidateBasis,definitions,markerIds,segments,pointAt,project,createCandidatePid,upgradeLegacy};
