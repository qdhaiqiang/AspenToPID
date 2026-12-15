/* 本地受限指令解析器；不执行大模型输出或任意代码。 */
function proposeRename(text, model) {
  if (typeof text !== 'string' || text.length > 300) throw new Error('指令过长或无效');
  const match = text.trim().match(/^(?:把|将)?\s*(设备|物流)\s*(.+?)\s*(?:的)?\s*名称\s*(?:改为|修改为|改成)\s*(\S(?:.*\S)?)\s*$/u);
  if (!match) throw new Error('未识别这条改图指令。移动设备时可以写“塔顶冷凝器移到精馏塔正上方”或“T-101 向右移动 50”。');
  const [, type, targetText, raw] = match, target=targetText.trim();
  const {splitInstructions,nameValue} = require('./edit-actions.js');
  const parts=splitInstructions(text);
  if(parts.unclosed || parts.clauses.length!==1 || !nameValue(raw)) throw new Error('请逐项预览这组指令，或用引号标出完整的新名称。');
  const name=nameValue(raw);
  if (name.length > 100) throw new Error('名称不能超过 100 个字符');
  const kind = type === '设备' ? 'unit' : 'stream';
  const items = kind === 'unit' ? model.units : model.streams;
  const hits = items.filter(item => [item.id,item.tag,item.name].some(value=>typeof value==='string'&&value.toUpperCase()===target.toUpperCase()));
  if (hits.length !== 1) throw new Error(hits.length ? '标识匹配多个对象，请使用唯一 ID' : '没有找到对应对象，请检查 ID 或位号');
  if (hits[0].name === name) throw new Error('名称没有变化');
  return { kind, id: hits[0].id, before: hits[0].name, after: name };
}
module.exports = { proposeRename };

function proposeChange(text, model, positions, labelPositions = {}, editContext = {}) {
  if (typeof text !== 'string' || text.length > 300) throw new Error('指令过长或无效');
  const unique = (kind,target) => {
    const items = kind === 'unit' ? model.units : model.streams;
    const hits=items.filter(item=>item.id.toUpperCase()===target.toUpperCase() || item.tag?.toUpperCase()===target.toUpperCase());
    if(hits.length!==1) throw new Error(hits.length?'标识匹配多个对象，请使用唯一 ID':'没有找到对应对象');
    return hits[0];
  };
  const resetRoute=text.trim().match(/^(?:请\s*)?(?:把|将)?\s*物流\s*(.+?)\s*的\s*(?:路线|走线|折点)\s*(?:恢复(?:为)?|改为|重置为)\s*自动(?:走线|布线)\s*[。！!]?$/iu)
    || text.trim().match(/^(?:请\s*)?(?:把|将)?\s*物流\s*([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*(?:的)?\s*(?:路线|走线|折点)?\s*(?:恢复(?:为)?|改为|重置为)\s*自动(?:走线|布线)\s*[。！!]?$/iu);
  if(resetRoute){
    const target=resetRoute[1].trim().toUpperCase(),hits=model.streams.filter(s=>[s.id,s.tag,s.name].some(v=>typeof v==='string'&&v.toUpperCase()===target));
    if(hits.length!==1)throw new Error(hits.length?'物流名称或标识匹配多个对象，请使用唯一 ID':'没有找到对应物流');
    const item=hits[0],key=`stream:${item.id}`;
    if(!positions||!Object.keys(positions).length)throw new Error('画布位置尚未准备好，请稍后重试');
    if(!Object.hasOwn(editContext.routes||{},key))throw new Error('该物流已经使用自动走线');
    const before=structuredClone(editContext.routes[key]);
    if(!require('./route-edit.js').validRoute(model,key,before))throw new Error('当前物流折点无效，请先检查图纸');
    return {operation:'route-reset',kind:'stream',id:item.id,before,after:null};
  }
  const boundaryMove=text.trim().match(/^(?:请\s*)?(?:把|将)?\s*物流\s*(.+?)\s*的\s*(输入|输出)(?:边界|连接符)\s*(?:向|往)?\s*(左|右|上|下)\s*(?:移动|平移|挪动|挪|移)\s*(\d+(?:\.\d+)?)\s*(?:(?:个\s*)?(?:画布单位|像素)|px)?\s*[。！!]?$/iu)
    || text.trim().match(/^(?:请\s*)?(?:把|将)?\s*物流\s*([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*(输入|输出)(?:边界|连接符)\s*(?:向|往)?\s*(左|右|上|下)\s*(?:移动|平移|挪动|挪|移)\s*(\d+(?:\.\d+)?)\s*(?:(?:个\s*)?(?:画布单位|像素)|px)?\s*[。！!]?$/iu);
  if(boundaryMove){
    const target=boundaryMove[1].trim().toUpperCase();
    const hits=model.streams.filter(s=>[s.id,s.tag,s.name].some(v=>typeof v==='string'&&v.toUpperCase()===target));
    if(hits.length!==1)throw new Error(hits.length?'物流名称或标识匹配多个对象，请使用唯一 ID':'没有找到对应物流');
    const item=hits[0],side=boundaryMove[2]==='输入'?'in':'out';
    if((side==='in'?item.from:item.to)!=null)throw new Error(`该物流没有图外${boundaryMove[2]}连接符`);
    const key=`boundary:${side}:${item.id}`,before=positions?.[key],distance=Number(boundaryMove[4]);
    if(!(distance>0&&distance<=10000))throw new Error('移动距离必须大于 0 且不超过 10000');
    if(!before||!Number.isFinite(before.x)||!Number.isFinite(before.y))throw new Error('图外连接符位置尚未准备好，请稍后重试');
    const direction=boundaryMove[3],after={x:before.x+(direction==='左'?-distance:direction==='右'?distance:0),y:before.y+(direction==='上'?-distance:direction==='下'?distance:0)};
    if(![after.x,after.y].every(Number.isFinite)||Math.abs(after.x)>1000000||Math.abs(after.y)>1000000)throw new Error('移动后坐标超出允许范围');
    return {operation:'move-boundary',kind:'stream',id:item.id,side,before:{...before},after};
  }
  const junctionMove=text.trim().match(/^(?:请\s*)?(?:把|将)?\s*连接点\s*(.+?)\s*(?:向|往)?\s*(左|右|上|下)\s*(?:移动|平移|挪动|挪|移)\s*(\d+(?:\.\d+)?)\s*(?:(?:个\s*)?(?:画布单位|像素)|px)?\s*[。！!]?$/iu);
  if(junctionMove){
    if(model?.schema_version!=='0.3.0'||!Array.isArray(model.junctions))throw new Error('当前图纸不支持连接点');
    const target=junctionMove[1].trim().toUpperCase();
    const hits=model.junctions.filter(j=>[j.id,j.name].some(v=>typeof v==='string'&&v.toUpperCase()===target));
    if(hits.length!==1)throw new Error(hits.length?'连接点名称或标识匹配多个对象，请使用唯一 ID':'没有找到对应连接点');
    const before=positions?.[`junction:${hits[0].id}`],distance=Number(junctionMove[3]),direction=junctionMove[2];
    if(!(distance>0&&distance<=10000))throw new Error('移动距离必须大于 0 且不超过 10000');
    if(!before||!Number.isFinite(before.x)||!Number.isFinite(before.y))throw new Error('连接点位置尚未准备好，请稍后重试');
    const after={x:before.x+(direction==='左'?-distance:direction==='右'?distance:0),y:before.y+(direction==='上'?-distance:direction==='下'?distance:0)};
    if(![after.x,after.y].every(Number.isFinite)||Math.abs(after.x)>1000000||Math.abs(after.y)>1000000)throw new Error('移动后坐标超出允许范围');
    return {operation:'move-junction',kind:'junction',id:hits[0].id,before:{...before},after};
  }
  const routeMatch=text.trim().match(/^(?:把|将)?\s*物流\s*([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*(?:的)?\s*折点\s*(?:设为|改为|设置为)\s*(.+?)\s*[。！!]?$/iu);
  if(routeMatch){
    const item=unique('stream',routeMatch[1]),key=`stream:${item.id}`;
    if(!positions||!Object.keys(positions).length)throw new Error('画布位置尚未准备好，请稍后重试');
    const parts=routeMatch[2].split(/\s*(?:;|；|和)\s*/u);
    if(parts.length>20||parts.some(p=>!/^\s*[+-]?\d+(?:\.\d+)?\s*[,，]\s*[+-]?\d+(?:\.\d+)?\s*$/u.test(p)))
      throw new Error('请明确填写 1 至 20 个折点坐标，例如 300,400；500,400');
    const after=parts.map(p=>{const [x,y]=p.split(/[,，]/u).map(Number);return {x,y}});
    if(!require('./route-edit.js').validRoute(model,key,after))throw new Error('折点坐标无效或超出允许范围');
    const before=Object.hasOwn(editContext.routes||{},key)?structuredClone(editContext.routes[key]):null;
    if(JSON.stringify(before)===JSON.stringify(after))throw new Error('物流折点没有变化');
    return {operation:'route-vertices',kind:'stream',id:item.id,before,after};
  }
  const near = text.trim().match(/^(?:请|把|将)?\s*(.+?)\s*(?:跟|和|与)\s*(.+?)\s*(?:应该|需要|要|请|尽量|可以)\s*(?:是|更|再)?\s*(?:紧挨着|挨着|靠近|近一些|近一点)(?:[，,]\s*不应该离这么远)?\s*[。！!]?$/u);
  if(near) {
    const resolve=phrase=>{
      const needle=phrase.trim().replace(/^设备/u,'').trim().toUpperCase();
      const candidates=model.units;
      const exact=candidates.filter(u=>[u.id,u.tag,u.name].some(v=>v?.toUpperCase()===needle));
      const hits=exact.length?exact:candidates.filter(u=>u.name?.toUpperCase().includes(needle));
      if(!needle || hits.length!==1)throw new Error(hits.length?'设备名称不唯一，请使用 ID 或位号':'没有找到对应设备，请使用名称、ID 或位号');
      return hits[0];
    };
    const target=resolve(near[1]),reference=resolve(near[2]);
    if(target.id===reference.id)throw new Error('请指定两个不同的设备');
    return nearMove(target,reference,positions,editContext.dimensions);
  }
  const relative = require('./edit-actions.js').relativePlacement(text);
  if(relative){
    const resolve = phrase => {
      const needle=phrase.toUpperCase();
      const exact=model.units.filter(u=>[u.id,u.tag,u.name].some(v=>v?.toUpperCase()===needle));
      const hits=exact.length?exact:(needle.length>=2?model.units.filter(u=>u.name?.toUpperCase().includes(needle)):[]);
      if(hits.length!==1)throw new Error(hits.length ? `设备名称“${phrase}”不唯一，请用位号或 ID 指定。` : `图中找不到设备“${phrase}”，请核对名称或位号。`);
      return hits[0];
    };
    const target=resolve(relative.target),reference=resolve(relative.reference);
    if(target.id===reference.id)throw new Error('目标设备和参照设备不能相同');
    return relativeMove(target,reference,relative.direction,positions,editContext.dimensions);
  }
  const draw = text.trim().match(/^画(?:图面)?(?:线|直线)\s*从\s*([+-]?\d+(?:\.\d+)?)\s*[,，]\s*([+-]?\d+(?:\.\d+)?)\s*到\s*([+-]?\d+(?:\.\d+)?)\s*[,，]\s*([+-]?\d+(?:\.\d+)?)\s*$/u);
  if (draw) {
    const values=draw.slice(1).map(Number);
    if(values.some(x=>!Number.isFinite(x)||Math.abs(x)>1000000) || (values[0]===values[2] && values[1]===values[3]))throw new Error('图面坐标无效');
    return {operation:'draw',kind:'annotation',id:'图面线条',before:null,after:[{x:values[0],y:values[1]},{x:values[2],y:values[3]}]};
  }
  const moveText=text.trim().match(/^(?:请)?(?:把|将)?\s*图面文字\s+([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*(?:向|往)?\s*(左|右|上|下)\s*(?:移动|平移|挪动|挪|移)\s*(\d+(?:\.\d+)?)\s*(?:(?:个\s*)?(?:画布单位|像素)|px)?\s*$/iu);
  if(moveText) {
    const item=(editContext.annotations || []).find(x=>x.id===moveText[1]&&x.kind==='text');
    if(!item)throw new Error('未找到图面文字');
    const distance=Number(moveText[3]);
    if(!(distance>0 && distance<=10000))throw new Error('移动距离必须大于 0 且不超过 10000');
    const dx=moveText[2]==='左'?-distance:moveText[2]==='右'?distance:0;
    const dy=moveText[2]==='上'?-distance:moveText[2]==='下'?distance:0;
    const after={x:item.position?.x+dx,y:item.position?.y+dy};
    if(![after.x,after.y].every(Number.isFinite)||Math.abs(after.x)>1e6||Math.abs(after.y)>1e6)throw new Error('移动后坐标超出允许范围');
    return {operation:'move-text',kind:'annotation',id:item.id,before:structuredClone(item),after};
  }
  const editText=text.trim().match(/^(?:请)?(?:把|将)?\s*图面文字\s+([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*(?:的内容)?\s*(?:改为|改成|修改为)\s*(\S(?:.*\S)?)\s*$/u);
  if(editText) {
    const item=(editContext.annotations || []).find(x=>x.id===editText[1]&&x.kind==='text'),after=editText[2].trim();
    if(!item)throw new Error('未找到图面文字');
    if(!after || after.length>200 || /[\r\n]/.test(after))throw new Error('文字须为不超过 200 字的单行');
    if(after===item.text)throw new Error('文字没有变化');
    return {operation:'edit-text',kind:'annotation',id:item.id,before:structuredClone(item),after};
  }
  const moveLine=text.trim().match(/^(?:请)?(?:把|将)?\s*图面线条\s+([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*(?:向|往)?\s*(左|右|上|下)\s*(?:移动|平移|挪动|挪|移)\s*(\d+(?:\.\d+)?)\s*(?:(?:个\s*)?(?:画布单位|像素)|px)?\s*$/iu);
  if(moveLine) {
    const item=(editContext.annotations || []).find(x=>x.id===moveLine[1]&&x.kind==='polyline');
    if(!item)throw new Error('未找到图面线条');
    const distance=Number(moveLine[3]);
    if(!(distance>0 && distance<=10000))throw new Error('移动距离必须大于 0 且不超过 10000');
    const dx=moveLine[2]==='左'?-distance:moveLine[2]==='右'?distance:0;
    const dy=moveLine[2]==='上'?-distance:moveLine[2]==='下'?distance:0;
    if(!Array.isArray(item.points) || item.points.length<2 || item.points.length>150)throw new Error('图面线条坐标无效');
    const after=item.points.map(p=>({x:p.x+dx,y:p.y+dy}));
    if(after.some(p=>![p.x,p.y].every(Number.isFinite)||Math.abs(p.x)>1e6||Math.abs(p.y)>1e6))throw new Error('移动后坐标超出允许范围');
    return {operation:'move-annotation',kind:'annotation',id:item.id,before:structuredClone(item),after};
  }
  const removeAnnotation=text.trim().match(/^(?:请)?(?:删除|移除)\s*(图面线条|图面文字)\s+([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*$/u);
  if(removeAnnotation) {
    const kind=removeAnnotation[1]==='图面文字'?'text':'polyline';
    const item=(editContext.annotations || []).find(x=>x.id===removeAnnotation[2]&&x.kind===kind);
    if(!item)throw new Error(`未找到${removeAnnotation[1]}`);
    return {operation:'delete',kind:'annotation',id:item.id,before:structuredClone(item),after:null,edit:{action:'delete-annotation',id:item.id}};
  }
  const deletion = text.trim().match(/^(?:删除|移除)\s*(设备|物流)\s*([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*$/u);
  if (deletion) {
    const kind=deletion[1]==='设备'?'unit':'stream', item=unique(kind,deletion[2]);
    const edit={action:kind==='unit'?'delete-unit':'delete-stream',id:item.id};
    require('./model-editor.js').applyEdit(model,editContext.pid,editContext.mapping || {},edit);
    return {operation:'delete',kind,id:item.id,before:item,after:null,edit};
  }
  const unitAddition = text.trim().match(/^新增设备\s+([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s+名称\s+(.+?)\s+类型\s+([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s+入口\s+([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s+(左|右|上|下)\s+出口\s+([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s+(左|右|上|下)\s*$/u);
  if (unitAddition) {
    const side = {左:'left',右:'right',上:'top',下:'bottom'};
    const edit={action:'add-unit',id:unitAddition[1],name:unitAddition[2],type:unitAddition[3],ports:[
      {id:unitAddition[4],direction:'in',side:side[unitAddition[5]]},
      {id:unitAddition[6],direction:'out',side:side[unitAddition[7]]}]};
    const after=require('./model-editor.js').applyEdit(model,editContext.pid,editContext.mapping || {},edit);
    return {operation:'add',kind:'unit',id:edit.id,before:null,after:after.units.find(x=>x.id===edit.id),edit};
  }
  const addition = text.trim().match(/^新增物流\s+([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s+名称\s+(.+?)\s+从\s+(界外|[A-Za-z0-9._-]+\/[A-Za-z0-9._-]+)\s+到\s+(界外|[A-Za-z0-9._-]+\/[A-Za-z0-9._-]+)\s*$/u);
  if (addition) {
    const parse = x => { if (x==='界外') return null; const [unit_id,port_id]=x.split('/'); return {unit_id,port_id}; };
    const edit={action:'add-stream',id:addition[1],name:addition[2],from:parse(addition[3]),to:parse(addition[4])};
    const after=require('./model-editor.js').applyEdit(model,editContext.pid,editContext.mapping || {},edit);
    return {operation:'add',kind:'stream',id:edit.id,before:null,after:after.streams.find(x=>x.id===edit.id),edit};
  }
  const tagMatch=text.trim().match(/^(?:把|将)?\s*(设备|物流)\s*([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*(?:的)?\s*位号\s*(?:设为|改为|修改为|改成)\s*(待定|[A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*$/u);
  if(tagMatch) {
    const kind=tagMatch[1]==='设备'?'unit':'stream', item=unique(kind,tagMatch[2]);
    const after=tagMatch[3]==='待定'?null:tagMatch[3];
    if((item.tag??null)===after)throw new Error('位号没有变化');
    if(after && (kind==='unit'?model.units:model.streams).some(x=>x.id!==item.id && x.tag?.toUpperCase()===after.toUpperCase()))throw new Error('位号已被同类对象使用');
    return {operation:'set-tag',kind,id:item.id,before:item.tag??null,after};
  }
  const labelMatch=text.trim().match(/^(?:把|将)?\s*物流\s*([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*(?:的)?\s*标注偏移(?:量)?\s*(?:设为|改为|设置为)\s*([+-]?\d+(?:\.\d+)?)\s*(?:像素|px)?\s*$/iu);
  if(labelMatch) {
    const item=unique('stream',labelMatch[1]), before=labelPositions[`stream:${item.id}`], offset=Number(labelMatch[2]);
    if(!before || !Number.isFinite(before.offset) || !Number.isFinite(before.distance))throw new Error('标注位置尚未准备好');
    if(!Number.isFinite(offset)||Math.abs(offset)>1000)throw new Error('标注偏移须在 -1000 至 1000 之间');
    if(offset===before.offset)throw new Error('标注偏移没有变化');
    return {operation:'label-offset',kind:'stream',id:item.id,before:{...before},after:{...before,offset}};
  }
  const condition=text.trim().match(/^(?:把|将)?\s*物流\s*([A-Za-z0-9][A-Za-z0-9._-]{0,79})\s*(?:的)?\s*(温度|绝压|质量流量)\s*(?:设为|改为|设置为)\s*(待定|[+-]?\d+(?:\.\d+)?)\s*(K|C|℃|Pa\(abs\)|kPa\(abs\)|bar\(abs\)|kg\/h|kg\/s|t\/h)?\s*$/iu);
  if(condition) {
    const item=unique('stream',condition[1]), label=condition[2], raw=condition[3], unit=condition[4];
    const field={温度:'temperature_k',绝压:'pressure_pa_abs',质量流量:'mass_flow_kg_h'}[label];
    let value=null;
    if(raw!=='待定') {
      if(!unit)throw new Error('请明确填写单位；压力必须标明绝压');
      const n=Number(raw), factors={temperature_k:{K:x=>x,C:x=>x+273.15,'℃':x=>x+273.15},pressure_pa_abs:{'Pa(abs)':x=>x,'kPa(abs)':x=>x*1000,'bar(abs)':x=>x*100000},mass_flow_kg_h:{'kg/h':x=>x,'kg/s':x=>x*3600,'t/h':x=>x*1000}};
      const convert=factors[field][unit]; if(!convert)throw new Error('单位与工况不匹配；压力须注明绝压');value=convert(n);
      if(!Number.isFinite(value)||(field==='temperature_k'&&(value<0.000001||value>1e12))||(field==='pressure_pa_abs'&&(value<0.000001||value>1e15))||(field==='mass_flow_kg_h'&&(value<0||value>1e15)))throw new Error('工况数值超出范围');
    } else if(unit)throw new Error('待定无需填写单位');
    if((item[field]??null)===value)throw new Error('工况没有变化');
    const next=structuredClone(model);next.streams.find(x=>x.id===item.id)[field]=value;
    if(model.provenance?.origin==='synthetic') {const errors=require('./validation.js').checkSyntheticBalance(next);if(errors.length)throw new Error(`合成案例修改后质量不守恒：${errors.join('；')}`);}
    return {operation:'set-condition',kind:'stream',id:item.id,field,before:item[field]??null,after:value,input:`${raw}${unit||''}`};
  }
  const move = text.trim().match(/^(?:请\s*)?(?:把|将)?\s*(?:设备\s*)?(.+?)\s*(?:向|往)?\s*(左|右|上|下)\s*(?:移动|平移|挪动|挪|移)\s*(\d+(?:\.\d+)?)\s*(?:(?:个\s*)?(?:画布单位|像素)|px)?\s*[。！!]?$/iu);
  if (!move) return proposeRename(text, model);
  const [, targetText, direction, distanceText] = move, target=targetText.trim().toUpperCase();
  const hits = model.units.filter(item => [item.id,item.tag,item.name].some(value=>typeof value==='string'&&value.toUpperCase()===target));
  if (hits.length !== 1) throw new Error(hits.length ? '设备名称或标识匹配多个对象，请使用唯一 ID' : '没有找到对应设备');
  const distance = Number(distanceText), before = positions?.[`unit:${hits[0].id}`];
  if (!(distance > 0 && distance <= 10000)) throw new Error('移动距离必须大于 0 且不超过 10000');
  if (!before || !Number.isFinite(before.x) || !Number.isFinite(before.y)) throw new Error('画布位置尚未准备好，请在流程图完成布局后重试');
  const dx = direction === '左' ? -distance : direction === '右' ? distance : 0;
  const dy = direction === '上' ? -distance : direction === '下' ? distance : 0;
  const after = { x: before.x + dx, y: before.y + dy };
  if (Math.abs(after.x) > 1000000 || Math.abs(after.y) > 1000000) throw new Error('移动后坐标超出允许范围');
  return { operation: 'move', kind: 'unit', id: hits[0].id, before: { ...before }, after };
}
module.exports.proposeChange = proposeChange;

function relativeMove(target, reference, direction, positions, dimensions, gap) {
  const key=`unit:${target.id}`, refKey=`unit:${reference.id}`, before=positions?.[key], anchor=positions?.[refKey];
  const size=dimensions?.[key], refSize=dimensions?.[refKey];
  if(!before||!anchor||!size||!refSize || ![before.x,before.y,anchor.x,anchor.y,size.width,size.height,refSize.width,refSize.height].every(Number.isFinite))
    throw new Error('画布位置尚未准备好，请稍后重试');
  // Leave room at the heads of vertically stacked vessels for piping and instruments.
  if (gap === undefined) gap = direction === 'above' || direction === 'below'
    ? Math.max(100, Math.min(size.height, refSize.height)) : 100;
  let x=anchor.x+(refSize.width-size.width)/2,y=anchor.y+(refSize.height-size.height)/2;
  if(direction==='above')y=anchor.y-size.height-gap;
  else if(direction==='below')y=anchor.y+refSize.height+gap;
  else if(direction==='left')x=anchor.x-size.width-gap;
  else if(direction==='right')x=anchor.x+refSize.width+gap;
  else throw new Error('相对方位无效');
  if(Math.abs(x)>1000000||Math.abs(y)>1000000)throw new Error('目标位置超出画布范围');
  return {operation:'move',kind:'unit',id:target.id,before:{...before},after:{x,y},
    relative:{reference_id:reference.id,reference_before:{...anchor},direction,gap,size:{...size},reference_size:{...refSize}}};
}
module.exports.relativeMove = relativeMove;

function nearMove(target,reference,positions,dimensions) {
  const a=positions?.[`unit:${target.id}`],b=positions?.[`unit:${reference.id}`];
  const s=dimensions?.[`unit:${target.id}`],r=dimensions?.[`unit:${reference.id}`];
  if(!a||!b||!s||!r || ![a.x,a.y,b.x,b.y,s.width,s.height,r.width,r.height].every(Number.isFinite))
    throw new Error('画布位置尚未准备好，请稍后重试');
  const sides=[['above',b.y-(a.y+s.height)],['below',a.y-(b.y+r.height)],
    ['left',b.x-(a.x+s.width)],['right',a.x-(b.x+r.width)]].filter(([,distance])=>distance>=0).sort((x,y)=>x[1]-y[1]);
  if(!sides.length)throw new Error('设备已重叠，请先手动调整位置再尝试靠近');
  if(sides[0][1]<=30)throw new Error('设备图面距离已不超过建议间距，无需继续靠近');
  const plan=relativeMove(target,reference,sides[0][0],positions,dimensions,30);
  plan.relative.mode='near';
  return plan;
}
module.exports.nearMove=nearMove;

// Resolve only an explicit reference to the currently selected model object.
// The server and the normal proposal validator still check every requested operation.
function resolveSelectedTarget(text,model,selected,bulkSelection=[],annotations=[]) {
  if(typeof text!=='string')throw new Error('指令无效');
  const matches=[...text.matchAll(/(?:当前)?选中(?:的)?(图面文字|图面线条|文字|线条|设备|物流|连接点)/gu)];
  if(!matches.length)return {text,selection:null};
  if(matches.length!==1)throw new Error('请在一条指令中只引用一次当前选中对象');
  const type=({文字:'图面文字',线条:'图面线条'})[matches[0][1]]||matches[0][1],kind=type==='设备'?'unit':type==='物流'?'stream':type==='连接点'?'junction':'annotation';
  if(kind==='unit' && Array.isArray(bulkSelection) && bulkSelection.length>1)throw new Error('当前选择了多个设备，请先只选择一个设备');
  if(selected?.kind!==kind || typeof selected.id!=='string')throw new Error(`请先选中一个${type}再输入指令`);
  const items=kind==='unit'?model?.units:kind==='stream'?model?.streams:kind==='junction'?model?.junctions:annotations;
  const hits=Array.isArray(items)?items.filter(x=>x.id===selected.id):[];
  if(hits.length!==1)throw new Error('当前选中对象已不存在，请重新选择');
  if(kind==='annotation' && hits[0].kind!==(type==='图面文字'?'text':'polyline'))throw new Error(`当前选中对象不是${type}，请重新选择`);
  const resolved=text.replace(matches[0][0],`${type} ${selected.id}`);
  if(resolved.length>300)throw new Error('指令过长，请缩短后重试');
  return {text:resolved,selection:{kind,id:selected.id}};
}
module.exports.resolveSelectedTarget=resolveSelectedTarget;
