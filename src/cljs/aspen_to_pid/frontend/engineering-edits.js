// Reuse the existing constrained geometry and model-edit parsers. Each action
// carries its complete typed payload, never a command or a general JSON patch.
const legacy=require('./change-proposal.js');
const bulk=require('./bulk-proposal.js');
const {names}=require('./instrument-edit.js');
const label=x=>[x.tag,x.name||x.function].filter(Boolean).join(' · ')||x.id;
const titles={'move-junction':'移动连接点',move:'移动设备','move-boundary':'移动界外连接符','set-tag':'更改位号',
  'route-vertices':'调整折点','route-reset':'恢复自动走线','label-offset':'调整标注',
  'set-condition':'修改物流工况','move-text':'移动文字','edit-text':'修改文字',
  'move-annotation':'移动线条',draw:'绘制图面线条',add:'新增对象',delete:'移除对象',
  arrange:'排列选中设备',reconnect:'更改物流两端'};
function display(v){
  if(v==null)return '无';
  if(typeof v!=='object')return String(v);
  if(v.name)return label(v);
  if(v.text)return v.text;
  if('x'in v&&'y'in v)return '('+v.x+', '+v.y+')';
  if('from'in v)return [v.from,v.to].map(p=>p?p.unit_id+'/'+p.port_id:'界外').join(' → ');
  return JSON.stringify(v);
}
function signal(text,ctx,matches){
  const candidates=(ctx.pid?.items||[]).filter(x=>x.status!=='rejected');
  const ids=matches(text,candidates);
  if(/信号|控制关系|控制回路|控制连接/.test(text)&&/撤回|新增|增加|建立|连接|添加/.test(text)){
    if(ids.length!==2)throw Error('请提供信号源和目标位号，例如「新增信号 TIC-204 到 TV-204」。');
    const idx=x=>Math.min(...[x.tag,x.id].filter(Boolean).map(s=>text.toLowerCase().indexOf(s.toLowerCase())).filter(n=>n>=0));
    const [from,to]=ids.sort((a,b)=>idx(a)-idx(b));
    if(from.kind!=='instrument'||/反向|互换|与|之间/.test(text)||!/(?:到|至|指向|→|->)/.test(text))
      throw Error('请按信号方向注明仪表位号及目标位号，用「到」分隔。');
    const prior=ctx.pid.signals?.find(s=>s.state==='draft'&&s.source_id===from.id&&s.target_id===to.id);
    const withdraw=text.includes('撤回');
    if(withdraw&&!prior)throw Error('未找到待撤回的有效信号。');
    if(!withdraw&&prior)throw Error('这两个对象间已有相同信号，未重复创建。');
    if(!withdraw&&ctx.pid.signals?.some(s=>s.state==='draft'&&s.target_id===to.id))throw Error('目标已有信号，请先核对原有控制关系。');
    if(!withdraw&&!/C$/.test(from.symbol_code||''))throw Error('源仪表未声明控制功能，不能自动把指示测点作为控制器。');
    return {op:withdraw?'withdraw_signal':'add_signal',id:prior?.id,source:from.id,dest:to.id,
      title:withdraw?'撤回控制信号':'新增控制信号',target:label(from)+' → '+label(to),before:withdraw?'有效草稿':'',after:withdraw?'撤回并保留记录':'控制关系草稿，待审核'};
  }
  if(ids.length&&/仪表|阀门|位号|功能/.test(text)&&/改为|改成|设为/.test(text)){
    const x=ids[0],tag=/位号/.test(text),after=text.split(/改为|改成|设为/).pop().trim();
    if(ids.length!==1||!(tag?/^[a-z][\w.-]{0,79}$/i.test(after):Object.hasOwn(names,after.toUpperCase())&&x.kind==='instrument'))throw Error('请明确单个位号，仪表功能请使用 TI、PI 等代码。');
    if(tag&&candidates.some(c=>c.tag?.toUpperCase()===after.toUpperCase()))throw Error('位号已占用。');
    if(!tag&&ctx.pid.signals?.some(s=>s.state==='draft'&&(s.source_id===x.id||s.target_id===x.id)))throw Error('该仪表已有控制关系，请先核对信号。');
    return {op:'update_control',id:x.id,field:tag?'tag':'symbol_code',title:tag?'更改控制对象位号':'更改仪表功能',target:label(x),
      before:tag?x.tag:x.symbol_code,after:tag?after:after.toUpperCase(),description:tag?undefined:names[after.toUpperCase()]};
  }
}
function extra(text,ctx,last,matches){
  if(/不要|不必|禁止|不再|别改/.test(text))return null;
  if(!bulk.operation(text))text=legacy.resolveSelectedTarget(text,ctx.model,ctx.selected,ctx.bulk||[],ctx.annotations||[]).text;
  const control=signal(text,ctx,matches);
  if(control)return control;
  const reconnect=text.match(/^(?:将|把)?\s*(?:物流)?\s*([\w.-]+)\s*重连(?:为)?\s*从\s*(界外|[\w.-]+\/[\w.-]+)\s*到\s*(界外|[\w.-]+\/[\w.-]+)$/);
  let plan;
  if(reconnect){
    const stream=ctx.model.streams.find(s=>[s.id,s.tag].includes(reconnect[1]));
    if(!stream)throw Error('未找到要重连的物流。');
    const end=value=>{
      if(value==='界外')return null;
      const [id,port_id]=value.split('/'),unit=ctx.model.units.filter(u=>[u.id,u.tag].includes(id));
      if(unit.length!==1)throw Error('端点设备无法唯一确定。');
      return {unit_id:unit[0].id,port_id};
    };
    plan={operation:'reconnect',id:stream.id,kind:'stream',before:{from:stream.from,to:stream.to},after:{from:end(reconnect[2]),to:end(reconnect[3])}};
  }else if(bulk.operation(text))plan=bulk.propose(text,ctx.model,ctx.bulk||[],ctx.positions,ctx.dimensions);
  else if(/位号|折点|走线|布线|图面文字|图面线条|绘制|画(?:图面)?(?:直)?线|标注偏移|平移|移动|挪|紧挨|靠近|[左右上下]移|移到|移至|放到|摆在|放在|新增设备|新增物流|删除|移除|(?:温度|绝压|压力|质量流量).*(?:改为|设为|改成)/.test(text)){
    const focus=last||ctx.selected;
    let command=text.replace(/([上下左右])移一点/g,'向$1移动 20').replace(/向向/g,'向');
    if(/^(?:把|将)?它/.test(command)&&focus)command=command.replace('它',focus.id);
    if(/^[A-Za-z]+-\d+\s*的?位号/.test(command)){
      const xs=matches(command.split('位号')[0],ctx.model.units);
      if(xs.length===1)command='设备 '+command;
    }
    plan=legacy.proposeChange(command,ctx.model,ctx.positions,ctx.labels,{...ctx,selected:focus});
  }
  if(!plan||!titles[plan.operation])return null;
  if(plan.operation==='set-condition'){
    const units={temperature_k:'K',pressure_pa_abs:'Pa(abs)',mass_flow_kg_h:'kg/h'};
    return {op:plan.operation,id:plan.id,kind:plan.kind,title:titles[plan.operation],target:label(ctx.model.streams.find(s=>s.id===plan.id)),
       before:plan.before==null?'待定':plan.before+' '+units[plan.field],after:plan.after==null?'待定':plan.after+' '+units[plan.field],payload:plan};
  }
  const entity=(plan.kind==='junction'?ctx.model.junctions:plan.kind==='stream'?ctx.model.streams:ctx.model.units).find(x=>x.id===plan.id);
  return {op:plan.operation,id:plan.id,kind:plan.kind,title:titles[plan.operation],target:entity?label(entity):plan.id||plan.ids?.join('、')||'当前页',
    before:plan.before==null?'':display(plan.before),after:display(plan.after),payload:plan};
}
module.exports={extra};
