/* 用户授权的典型连续精馏候选；不作为已确认工艺或设备接管。 */
const revision = 'continuous-distillation-candidate/1';
const basis = '用户授权的典型连续精馏候选（continuous-distillation-candidate/1）；角色、介质用途和相态均待工程确认';

// 此表只用于本项目 T101 单模块展开；不能按设备名称推断其他项目的方案。
const definitions = Object.freeze({
  'CAND-FEED-TANK': {role:'feed-tank', ports:{in:['feed-in'],out:['feed-out']}},
  'CAND-FEED-PUMP': {role:'feed-pump', ports:{in:['pump-suction'],out:['pump-discharge']}},
  'T101CONT': {role:'distillation-column',ports:{feed:['feed-in'],reflux:['reflux-in','liquid'],boilup:['boilup-in'],top:['overhead-out','vapor'],bottom:['bottoms-out','liquid']}},
  'CAND-CONDENSER': {role:'overhead-condenser',ports:{in:['vapor-in','vapor'],out:['condensate-out','liquid']}},
  'CAND-REFLUX-DRUM': {role:'reflux-drum',ports:{in:['condensate-in','liquid'],product:['product-out','liquid'],reflux:['reflux-out','liquid']}},
  'CAND-REFLUX-PUMP': {role:'reflux-pump',ports:{in:['pump-suction','liquid'],out:['pump-discharge','liquid']}},
  'CAND-REBOILER': {role:'reboiler',ports:{in:['bottoms-in','liquid'],boilup:['boilup-out'],bottoms:['product-out','liquid']}}
});

function addAssumption(object, field, value) {
  if (object[field] != null) return;
  object[field] = value;
  object.field_provenance = {...object.field_provenance, [field]:{origin:'assumption',source_reference:basis}};
}

function annotateCandidateUnits(units, columnId = 'T101CONT') {
  return units.map(original => {
    const unit = structuredClone(original), definition = definitions[unit.id] || (unit.id === columnId ? definitions.T101CONT : null);
    if (!definition) return unit;
    addAssumption(unit,'process_role',definition.role);
    for (const port of unit.ports || []) {
      const specification = definition.ports[port.id];
      if (!specification) continue;
      addAssumption(port,'process_role',specification[0]);
      addAssumption(port,'service','process');
      if (specification[1]) addAssumption(port,'phase',specification[1]);
    }
    return unit;
  });
}
// Resolve a selected continuous scheme without relying on the chemical species, tags or labels.
// Old generated inputs carry the original role IDs in place of explicit port and equipment roles.
function connections(model, historical) {
  const scheme=model?.candidate_scheme, bindings=scheme?.bindings;
  if (scheme ? (scheme.id!=='continuous-distillation' || scheme.version!=='1.0.0' || scheme.status!=='assumption') : !historical)
    return null;
  if (!Array.isArray(model.units) || !Array.isArray(model.streams)) return null;
  const only=matches=>matches.length===1 ? matches[0] : null;
  const units={};
  for (const [key, original, type] of [
    ['tank','CAND-FEED-TANK','vessel'],['feedPump','CAND-FEED-PUMP','pump'],['tower','T101CONT','distillation-column'],
    ['condenser','CAND-CONDENSER','heat-exchanger'],['drum','CAND-REFLUX-DRUM','vessel'],
    ['refluxPump','CAND-REFLUX-PUMP','pump'],['reboiler','CAND-REBOILER','heat-exchanger']]) {
    const definition=definitions[original];
    const legacyId=key==='tower' ? (bindings?.column_id || original) : original;
    const unit=only(model.units.filter(u=>u.type===type &&
      (u.process_role ? u.process_role===definition.role : u.id===legacyId)));
    if (!unit) return null;
    units[key]={unit, definition};
  }
  function endpoint(key, portName, direction) {
    const {unit, definition}=units[key];
    const role=definition.ports[portName][0];
    const port=only((unit.ports || []).filter(p=>p.direction===direction && (!p.service || p.service==='process') &&
      (p.process_role ? p.process_role===role : p.id===portName)));
    if (!port) return null;
    return only(model.streams.filter(s=>{
      const end=direction==='in' ? s.to : s.from;
      return end?.unit_id===unit.id && end.port_id===port.id;
    }));
  }
  const streams={};
  for (const [key, from, outlet, to, inlet] of [
    ['raw',null,null,'tank','in'],['feedSuction','tank','out','feedPump','in'],
    ['feed','feedPump','out','tower','feed'],['overhead','tower','top','condenser','in'],
    ['condensate','condenser','out','drum','in'],['distillate','drum','product',null,null],
    ['refluxSuction','drum','reflux','refluxPump','in'],['reflux','refluxPump','out','tower','reflux'],
    ['draw','tower','bottom','reboiler','in'],['boilup','reboiler','boilup','tower','boilup'],
    ['bottoms','reboiler','bottoms',null,null]]) {
    const left=from && endpoint(from,outlet,'out'), right=to && endpoint(to,inlet,'in');
    const stream=left || right;
    if (!stream || (from ? left!==stream : stream.from!=null) || (to ? right!==stream : stream.to!=null)) return null;
    streams[key]=stream.id;
  }
  const ids=Object.fromEntries(Object.entries(units).map(([key,value])=>[key,value.unit.id]));
  for (const uid of [ids.feedPump,ids.refluxPump]) {
    if (['from','to'].some(side=>model.streams.filter(s=>s[side]?.unit_id===uid).length!==1)) return null;
  }
  const declared=bindings || (historical && !scheme &&
    {column_id:'T101CONT',feed_stream_id:'FEED',distillate_stream_id:'DIST',bottoms_stream_id:'BOTTOM'});
  if (!declared || declared.column_id!==ids.tower || declared.feed_stream_id!==streams.feed ||
      declared.distillate_stream_id!==streams.distillate || declared.bottoms_stream_id!==streams.bottoms) return null;
  return {...ids,...streams};
}
module.exports = {revision,basis,annotateCandidateUnits,connections};
