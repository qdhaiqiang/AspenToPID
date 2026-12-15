/* Explicit process edits. No equipment ports or stream topology are inferred. */
const {requireLegacyModel} = require('./legacy-model-guard.js');
const {checkSyntheticBalance} = require('./validation.js');
const ID = /^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$/;
const manual = () => ({origin:'manual',source_reference:'用户绘图编辑'});
const cleanText = (value, limit, what) => {
  const result = typeof value === 'string' ? value.trim() : '';
  if (!result || result.length > limit) throw new Error(`${what}不能为空或超过 ${limit} 个字符`);
  return result;
};
const idValue = (value, what) => {
  const result = cleanText(value, 80, what);
  if (!ID.test(result)) throw new Error(`${what}只能包含字母、数字、点、下划线和连字符`);
  return result;
};
const unique = (items, id, tag) => {
  if (items.some(x => x.id.toLowerCase() === id.toLowerCase())) throw new Error('ID 已存在');
  if (tag && items.some(x => x.tag?.trim().toLowerCase() === tag.toLowerCase())) throw new Error('位号已被同类对象使用');
};
function endpoint(model, value, direction) {
  if (value == null) return null;
  const unit = model.units.find(u => u.id === value.unit_id);
  const port = unit?.ports.find(p => p.id === value.port_id && p.direction === direction);
  if (!port) throw new Error('所选端口不存在或流向不匹配');
  if (model.streams.some(s => [s.from,s.to].some(e => e?.unit_id === unit.id && e.port_id === port.id)))
    throw new Error('所选端口已被其他物流占用');
  return {unit_id:unit.id,port_id:port.id};
}
function applyEdit(model, pid, mapping, edit) {
  if (!model || !edit || typeof edit !== 'object') throw new Error('缺少工艺数据或编辑操作');
  requireLegacyModel(model);
  const next = structuredClone(model);
  if (edit.action === 'add-unit') {
    if (next.units.length >= 100) throw new Error('设备数量已达上限');
    const id=idValue(edit.id,'设备 ID'), name=cleanText(edit.name,200,'设备名称');
    const tag=typeof edit.tag==='string' && edit.tag.trim() ? cleanText(edit.tag,80,'设备位号') : null;
    unique(next.units,id,tag);
    if (!Object.prototype.hasOwnProperty.call(mapping,edit.type)) throw new Error('设备类型未配置图例');
    if (!Array.isArray(edit.ports) || edit.ports.length < 1 || edit.ports.length > 40) throw new Error('请明确添加至少一个端口');
    const seen=new Set();
    const ports=edit.ports.map(p=>{
      const portId=idValue(p.id,'端口 ID');
      if(seen.has(portId.toLowerCase()))throw new Error('端口 ID 重复');seen.add(portId.toLowerCase());
      if(!['in','out'].includes(p.direction))throw new Error('端口方向无效');
      if(p.side && !['left','right','top','bottom'].includes(p.side))throw new Error('端口方位无效');
      return {id:portId,direction:p.direction,...(p.side?{side:p.side,field_provenance:{side:manual()}}:{})};
    });
    next.units.push({id,name,type:edit.type,ports,field_provenance:{name:manual(),type:manual(),...(tag?{tag:manual()}:{})},...(tag?{tag}:{})});
  } else if(edit.action === 'add-port') {
    const unit=next.units.find(u=>u.id===edit.unit_id);
    if(!unit)throw new Error('设备不存在');
    if(unit.ports.length>=40)throw new Error('设备端口已达上限');
    const id=idValue(edit.id,'端口 ID');
    if(unit.ports.some(p=>p.id.toLowerCase()===id.toLowerCase()))throw new Error('端口 ID 重复');
    if(!['in','out'].includes(edit.direction) || !['left','right','top','bottom'].includes(edit.side))throw new Error('请明确端口方向和图面方位');
    unit.ports.push({id,direction:edit.direction,side:edit.side,field_provenance:{side:manual()}});
  } else if(edit.action === 'delete-port') {
    const unit=next.units.find(u=>u.id===edit.unit_id);
    if(!unit || !unit.ports.some(p=>p.id===edit.id))throw new Error('设备或端口不存在');
    if(unit.ports.length<=1)throw new Error('设备至少保留一个端口');
    if(next.streams.some(s=>[s.from,s.to].some(e=>e?.unit_id===unit.id && e.port_id===edit.id)))throw new Error('端口仍连接物流，请先删除或重新连接相关物流');
    unit.ports=unit.ports.filter(p=>p.id!==edit.id);
  } else if(edit.action === 'add-stream') {
    if(next.streams.length>=300)throw new Error('物流数量已达上限');
    const id=idValue(edit.id,'物流 ID'),name=cleanText(edit.name,200,'物流名称');
    const tag=typeof edit.tag==='string' && edit.tag.trim()?cleanText(edit.tag,80,'物流位号'):null;
    unique(next.streams,id,tag);
    const from=endpoint(next,edit.from,'out'), to=endpoint(next,edit.to,'in');
    if(!from && !to)throw new Error('来源和去向不能同时为界外');
    next.streams.push({id,name,from,to,temperature_k:null,pressure_pa_abs:null,mass_flow_kg_h:null,mass_fractions:null,
      field_provenance:{name:manual(),from:manual(),to:manual(),...(tag?{tag:manual()}:{})},...(tag?{tag}:{})});
  } else if(edit.action === 'delete-unit') {
    if(next.units.length<=1)throw new Error('至少保留一台设备');
    if(!next.units.some(u=>u.id===edit.id))throw new Error('设备不存在');
    if(next.drawing_rules?.unit_symbols?.[edit.id])throw new Error('该设备已有专属图例，请先恢复类型默认图例，再删除设备');
    if(next.streams.some(s=>s.from?.unit_id===edit.id || s.to?.unit_id===edit.id))throw new Error('设备仍连接物流，请先删除或重新连接相关物流');
    next.units=next.units.filter(u=>u.id!==edit.id);
  } else if(edit.action === 'delete-stream') {
    if(next.streams.length<=1)throw new Error('至少保留一条物流');
    if(!next.streams.some(s=>s.id===edit.id))throw new Error('物流不存在');
    if(pid?.items?.some(item=>item.stream_id===edit.id))throw new Error('该物流已有 P&ID 候选，须保留以维护审核记录');
    next.streams=next.streams.filter(s=>s.id!==edit.id);
  } else throw new Error('不支持的编辑操作');
  next.schema_version='0.2.0'; next.provenance.review_status='unreviewed';
  if(next.provenance.origin==='synthetic' && checkSyntheticBalance(next).length)throw new Error('编辑后合成案例质量不平衡');
  return next;
}
module.exports={applyEdit};
