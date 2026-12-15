/* The authorized continuous-distillation study may propose causes and effects.
   References are model object IDs. No setpoint, SIL claim or plant command is generated. */
const studyBasis='甲醇水合成案例参照客户 DWG 的 HOLD-04 拟设。动作、独立性、复位方式及设定值待工程审核。';
const projectBasis='按连续精馏候选的设备、进料和再沸热源拟设。仪表位号和切断、停泵动作待审核。请核定触发值、单位、延时、复位及测量独立性。';
function proposeInterlocks(pid, bindings, basis=studyBasis) {
  const {tower, drum, feed, feedPump, refluxPump}=bindings;
  if (Object.hasOwn(pid,'interlocks') || !tower || !drum || !feed || !feedPump || !refluxPump ||
      !bindings.overhead || !bindings.bottoms || !bindings.distillate) return pid;
  const supply=(fluid,uid)=>(pid.utilities || []).filter(u=>u.fluid_code===fluid && u.unit_id===uid && u.direction==='supply' && u.kind!=='relief');
  const waters=supply('CWS',bindings.condenser), heaters=supply('STM',bindings.reboiler);
  if (waters.length!==1 || heaters.length!==1) return pid;
  const cooling=waters[0], steam=heaters[0];
  const existingIds=new Set(pid.items.map(i=>i.id));
  const reserved=new Set([...pid.items,...pid.utilities].map(item=>item.tag).concat(bindings.tags || [],
    ...(pid.pump_stations || []).map(s=>Object.values(s.tags))).filter(Boolean).map(t=>t.toUpperCase()));
  function tag(prefix, first) {
    let index=first;
    while (reserved.has(prefix+'-'+index)) index++;
    const id=prefix+'-'+index;
    reserved.add(id);
    return id;
  }
  function shutoff(id, stream_id, name, number, distance) {
    return {id,kind:'valve',stream_id,function:name,tag:tag('SDV',number),status:'proposed',reviewer:null,
      note:basis,position:null,pfd_anchor:{distance,offset:0}};
  }
  const inlet=shutoff('feed-shutdown',feed,'进料紧急切断阀',101,.82);
  const heating=shutoff('steam-shutdown','utility:'+steam.id,'再沸蒸汽紧急切断阀',102,bindings.steamTripDistance ?? .35);
  const effects=[
    {kind:'valve',id:inlet.id,action:'close'}, {kind:'valve',id:heating.id,action:'close'},
    {kind:'pump',id:feedPump,action:'stop'}, {kind:'pump',id:refluxPump,action:'stop'}
  ];
  if (bindings.bottomPump) effects.push({kind:'pump',id:bindings.bottomPump,action:'stop'});
  const rows=[
    ['column-pressure-hh','PSHH',901,'塔顶压力高高','unit',tower,[0,1,2]],
    ['column-level-ll','LSLL',902,'塔釜液位低低','unit',tower,bindings.bottomPump?[1,4]:[1]],
    ['drum-level-ll','LSLL',903,'回流罐液位低低','unit',drum,[3]],
    ['cooling-flow-l','FSL',904,'塔顶冷却水流量低','utility',cooling.id,[0,1,2]],
    ['manual-stop','HS',905,'现场手动急停','manual',null,effects.map((_,i)=>i)]
  ];
  const sensors=[];
  const measurements=[
    ['PIT',bindings.overhead,{unit_id:tower,side:'left',fraction:.25,dx:-158,dy:-70}],
    ['LIT',bindings.bottoms,{unit_id:tower,side:'right',fraction:.88,dx:139,dy:50}],
    ['LIT',bindings.distillate,{unit_id:drum,side:'right',fraction:.65,dx:150,dy:90}],
    ['FT','utility:'+cooling.id,null]
  ];
  const interlocks=rows.map(([id,prefix,no,cause,kind,source,indices],index)=>{
    const row={id,tag:tag(prefix,no),cause,source_kind:kind,source_id:source,basis,effects:indices.map(i=>({...effects[i]}))};
    const measurement=measurements[index];
    if (measurement?.[1]) {
      const [code,stream,anchor]=measurement;
      const sensor={id:'trip-'+id,kind:'instrument',stream_id:stream,function:cause+'联锁测量',
        symbol_code:code,tag:tag(code,no),status:'proposed',reviewer:null,note:basis,position:null};
      if (anchor) sensor.equipment_anchor=anchor;
      else sensor.pfd_anchor={distance:.70,offset:108};
      sensors.push(sensor);
      row.sensor_id=sensor.id;
    }
    return row;
  });
  const added=[inlet,heating,...sensors];
  if (added.some(item=>existingIds.has(item.id))) return pid;
  return {...pid,items:[...pid.items,...added],interlocks};
}
function tripValves(pid) {
  return (pid?.interlocks || []).flatMap(row => row.effects.filter(e=>e.kind==='valve').map(e=>e.id));
}
module.exports={proposeInterlocks,projectBasis,tripValves};
