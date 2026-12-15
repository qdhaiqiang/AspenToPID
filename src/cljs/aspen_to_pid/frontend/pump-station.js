/* Pump station detail for an explicitly proposed continuous-distillation design.
   One schematic supplies both the browser and the native CAD paper entities. */
const {symbols} = require('./customer-symbols-v2.js');

const parts = {
  pump: ['pump','离心泵'], inlet: ['isolation','吸入口隔离阀'], strainer: ['filter','吸入口 Y 型过滤器'],
  check: ['check','出口止回阀'], outlet: ['isolation','出口隔离阀'], recycle: ['restriction','最小流量固定孔板'],
  vent: ['isolation','高点放空阀'], drain: ['isolation','低点排液阀'], thermal: ['thermal','隔离液段热泄放阀']
};
const optional = {strainer:'filter',recycle:'minimum_flow',vent:'closed_vent',drain:'closed_drain'};
const basis = '客户甲醇水参考图的泵组配置。备用机、过滤器压降、泵的最小连续稳定流量和密闭系统接收条件均为本次审图候选。';
const studyConfiguration={standby:true,filter:true,minimum_flow:true,closed_vent:true,closed_drain:true,thermal_relief:true,basis};
const projectConfiguration={standby:false,filter:false,minimum_flow:false,closed_vent:false,closed_drain:false,thermal_relief:false,
  basis:'进出口沿用当前工艺模型。吸入隔离、排出止回和隔离阀按典型离心泵配管拟设，阀件和支路位号待核定。备用泵、过滤和最小流量返回等选项需项目设备及管线依据。'};

function propose(model, pid, pumpIds, returnUnits={}, configuration=studyConfiguration) {
  if (Object.hasOwn(pid,'pump_stations')) return pid;
  const taken = new Set([...model.units,...model.streams,...pid.items,...pid.utilities,...(pid.interlocks||[])].map(x=>(x.tag||'').toUpperCase()));
  const stations = [];
  for (const uid of new Set(pumpIds.filter(Boolean))) {
    const pump=model.units.find(u=>u.id===uid && u.type==='pump');
    const ins=model.streams.filter(s=>s.to?.unit_id===uid), outs=model.streams.filter(s=>s.from?.unit_id===uid);
    if (!pump || ins.length!==1 || outs.length!==1) continue;
    const nozzle=(end,direction,role)=>pump.ports?.some(p=>p.id===end.port_id && p.direction===direction &&
      (!p.service || p.service==='process') && (!p.process_role || p.process_role===role));
    if (!nozzle(ins[0].to,'in','pump-suction') || !nozzle(outs[0].from,'out','pump-discharge')) continue;
    const tags={};
    for (const train of ['A','B']) {
      let number=610+stations.length*20+(train==='A'?0:10);
      for (const [role,prefix] of Object.entries({pump:'P',inlet:'HV',strainer:'STR',check:'NRV',outlet:'HV',recycle:'RO',vent:'HV',drain:'HV',thermal:'TRV'})) {
        let tag=role==='pump' && /^[A-Za-z0-9][A-Za-z0-9._/-]{0,22}$/.test(pump.tag || '') ? pump.tag+train : prefix+'-'+number;
        while (taken.has(tag.toUpperCase())) tag=prefix+'-'+(++number)+train;
        tags[train+'-'+role]=tag;
        taken.add(tag.toUpperCase());number++;
      }
    }
    stations.push({unit_id:uid,inlet:ins[0].id,outlet:outs[0].id,...configuration,tags,
      ...(returnUnits[uid]?{return_unit_id:returnUnits[uid]}:{})});
  }
  return stations.length?{...pid,pump_stations:stations}:pid;
}

const glyphs={};
// Coordinates are the measured pipe axis and nozzle positions in the built-in
// 144 × 74 customer block. The motor remains attached to the centrifugal pump.
for (const [kind,name,cx,cy,span,width] of [
  ['pump','离心泵',72,20.5883,25.1766,22], ['isolation','闸阀',72,37,116,21],
  ['filter','Y型过滤器',72,28.0997,80.3988,26], ['check','止回阀',72,37,116,23],
  ['thermal','安全阀',79.25,37,58,24]
]) {
  const source=symbols.find(s=>s.file===1 && s.name===name).geometry, scale=width/span;
  const f=(n,origin)=>Number(((n-origin)*scale).toFixed(5));
  const paths=source.elements.filter(e=>e.kind==='path').map(e=>{
    let ordinate=0;
    const d=e.d.replace(/[-+]?(?:\d+\.?\d*|\.\d+)(?:e[-+]?\d+)?/gi,n=>{const x=ordinate++%2===0;return f(Number(n),x?cx:cy)*(kind==='thermal'&&x?-1:1)});
    return {d,fill:e.fill,stroke:e.stroke};
  });
  const texts=source.elements.filter(e=>e.kind==='text' && e.text).map(e=>({
    x:f(e.transform[4],cx),y:f(e.transform[5],cy),height:e.font_size*e.transform[3]*scale*.716,text:e.text
  }));
  glyphs[kind]={width,paths,texts,source:'客户图例（一） '+name};
}
glyphs.restriction={width:4,source:'按工艺孔板惯例自绘，待工程核对',texts:[],
  paths:[{d:'M -2 -7 L -2 -1 M -2 1 L -2 7 M 2 -7 L 2 -1 M 2 1 L 2 7',fill:'none',stroke:'ink'}]};

function schematic(model, station) {
  const units=new Map(model.units.map(u=>[u.id,u])), streams=new Map(model.streams.map(s=>[s.id,s]));
  const uid=station.unit_id, pump=units.get(uid), inlet=streams.get(station.inlet), outlet=streams.get(station.outlet);
  if (!pump || inlet?.to?.unit_id!==uid || outlet?.from?.unit_id!==uid) throw Error('泵组详图的进出口与主图不一致');
  const scene={id:uid,title:[pump.tag,pump.name].filter(Boolean).join(' '),paths:[],labels:[],dots:[],devices:[],glyphs};
  scene.notes=[station.basis];
  if (station.basis===basis && station.minimum_flow && station.closed_vent && station.closed_drain && station.thermal_relief) {
    scene.notes=['设备符号取自客户图例（一）。RO 为拟设固定节流孔板。VR 为密闭放空接口，CD 为密闭排液接口。',
      '热泄放支线保护出口止回阀和隔离阀间的拟设充液段。审核泵最小连续流量、受热工况、泄放能力及接收系统背压。'];
  }
  const pipe=(id,points)=>scene.paths.push({id,points});
  const text=(x,y,value,h=3.8,align='middle')=>scene.labels.push({x,y,text:value,height:h,align});
  const dot=(x,y)=>scene.dots.push([x,y]);
  const arrow=(id,x,y,sign=1)=>pipe(id,[[x-sign*3.4,y-1.8],[x,y],[x-sign*3.4,y+1.8]]);
  const reference=s=>s.tag||s.name;
  const feedName=inlet.from ? (units.get(inlet.from.unit_id)?.tag||inlet.from.unit_id) : (inlet.boundary?.location||'原料系统界区');
  const recycleName=station.return_unit_id ? (units.get(station.return_unit_id)?.tag||station.return_unit_id)+' 塔釜' : feedName;
  const depart=outlet.to ? (units.get(outlet.to.unit_id)?.tag||outlet.to.unit_id) : '产品界区';
  const trains=station.standby?[['A',117],['B',303]]:[['A',195]];
  const center=trains.reduce((a,item)=>a+item[1],0)/trains.length;
  pipe('suction-header',[[20,center],[92,center]]);
  pipe('discharge-header',[[677,center],[785,center]]);
  arrow('in-direction',64,center);arrow('out-direction',759,center);
  text(22,center-10,'来自 '+feedName,4,'start');text(22,center+12,reference(inlet),3.8,'start');
  text(780,center-10,'至 '+depart,4,'end');text(780,center+12,reference(outlet),3.8,'end');
  if (trains.length===2) for(const x of [92,677]) {
    pipe(x===92?'suction-split':'discharge-join',[[x,trains[0][1]],[x,trains[1][1]]]);dot(x,center);
  }
  for (const [train,y] of trains) {
    const id=role=>train+'-'+role;
    const part=(role,x,at,angle,pipeId,labelX,labelY)=>{
      const [kind,name]=parts[role];
      const tag=station.tags[id(role)];
      scene.devices.push({id:id(role),kind,name,tag,pipe:pipeId,x,y:at,angle,labelX,labelY,train});
      return glyphs[kind].width/2;
    };
    const main=id('process');
    const lineDevices=[['inlet',155],['strainer',228],['pump',329],['check',477],['outlet',592]];
    let last=92;
    for (const [role,x] of lineDevices) {
      if (optional[role]&&!station[optional[role]]) continue;
      const half=part(role,x,y,0,main,x,y-17);
      pipe(main+':'+role,[[last,y],[x-half,y]]);last=x+half;
    }
    pipe(main+':end',[[last,y],[677,y]]);arrow(id('direction'),646,y);
    text(98,y+15,train==='A'?'运行支路 A':'备用支路 B',3.6,'start');
    if (station.minimum_flow) {
      const yy=y-62, pid=id('minimum-return'), half=part('recycle',510,yy,0,pid,510,yy-11);
      dot(403,y);pipe(pid+':in',[[403,y],[403,yy],[510-half,yy]]);
      pipe(pid+':out',[[510+half,yy],[747,yy]]);arrow(pid+':flow',706,yy);
      text(746,yy-9,'最小流量返回 '+recycleName,3.8,'end');
    }
    if (station.closed_vent) {
      const yy=y-38, pid=id('vent-header'), half=part('vent',260,yy,0,pid,260,yy-10);
      dot(290,y);pipe(pid+':in',[[290,y],[290,yy],[260+half,yy]]);
      pipe(pid+':out',[[260-half,yy],[124,yy]]);arrow(pid+':flow',137,yy,-1);
      text(123,yy-8,'VR 密闭放空界区',3.5,'start');
    }
    if (station.thermal_relief) {
      // The protected liquid pocket is bounded by the discharge check and the
      // outlet isolating valve, not the entire pump or its suction tank.
      const yy=y-33,pid=id('thermal-return'),k=24/58;
      part('thermal',552,yy,0,pid,552,yy-18);
      dot(552,y);pipe(pid+':in',[[552,y],[552,yy+29*k]]);
      pipe(pid+':out',[[552+29*k,yy],[747,yy]]);arrow(pid+':flow',706,yy);
      text(746,yy-8,'TR 密闭液体泄放界区',3.5,'end');
    }
    if (station.closed_drain) {
      const yy=y+52, pid=id('drain-header'), half=part('drain',464,yy,0,pid,464,yy-10);
      dot(361,y);pipe(pid+':in',[[361,y],[361,yy],[464-half,yy]]);
      pipe(pid+':out',[[464+half,yy],[747,yy]]);arrow(pid+':flow',706,yy);
      text(746,yy-8,'CD 密闭排液界区',3.5,'end');
    }
  }
  const manifold=scene.paths.find(path=>path.id==='discharge-join');
  if (manifold) {
    const [[x,top],[,bottom]]=manifold.points;
    const crossings=new Set();
    for (const path of scene.paths) for (let i=1;i<path.points.length;i++) {
      const [[x1,y1],[x2,y2]]=[path.points[i-1],path.points[i]];
      if (y1===y2 && y1>top && y1<bottom && Math.min(x1,x2)<x && Math.max(x1,x2)>x)
        crossings.add(y1);
    }
    const radius=3.2;
    manifold.points=[[x,top]];
    manifold.bulges=[0];
    let d='M '+x+' '+top;
    for (const y of [...crossings].sort((a,b)=>a-b)) {
      manifold.points.push([x,y-radius],[x,y+radius]);
      // In CAD the positive Y axis points upwards, so this right-hand arc is clockwise.
      manifold.bulges.push(-1,0);
      d+=' L '+x+' '+(y-radius)+' A '+radius+' '+radius+' 0 0 1 '+x+' '+(y+radius);
    }
    manifold.points.push([x,bottom]);manifold.bulges.push(0);
    manifold.svg=d+' L '+x+' '+bottom;
  }
  return scene;
}
module.exports={propose,schematic,projectConfiguration};
