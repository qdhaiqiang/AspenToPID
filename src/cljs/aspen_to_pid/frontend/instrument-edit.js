/* Resolve the process tap first. Only the renderer supplies screen geometry. */
const {segmentHits}=require('./auto-labels.js');
const names={TI:'温度指示',PI:'压力指示',FI:'流量指示',LI:'液位指示',TT:'温度变送',PT:'压力变送',FT:'流量变送',LT:'液位变送',TIC:'温度指示控制',PIC:'压力指示控制',FIC:'流量指示控制',LIC:'液位指示控制'};
const cue=/显示.{0,8}(?:温度|压力)|温度和压力|压力和温度|(?:加|装|增设)(?:一?[个只块台])?表(?:[。！!\s]|$)|仪表|测点|温度表|温度计|压力表|流量计|液位计|温度指示|压力指示|流量指示|液位指示|变送器|\b[TPLF](?:IC?|T)\b/i;
const isAdd=t=>cue.test(t)&&/增|加|装|布置|设置|设一|放/.test(t);
const preserve=t=>/^(?:保留|不改|不要改|别改)(?:原有?|已有)?(?:控制)?(?:回路|信号|控制关系|接管|管线)$/.test(t);
function codeOf(t){
  const codes=[...t.toUpperCase().matchAll(/\b([TPLF](?:IC?|T))\b(?!-\d)/g)].map(m=>m[1]);
  for(const m of t.matchAll(/(温度|压力|流量|液位)(指示控制|变送器?|指示|计|表)/g)){
    codes.push(({温度:'T',压力:'P',流量:'F',液位:'L'})[m[1]]+(m[2].includes('控制')?'IC':m[2].startsWith('变送')?'T':'I'));
  }
  // A shared qualifier applies to both variables in “显示温度和压力的仪表”.
  const pair=/(温度|压力)\s*(?:和|与|及|、|\/|还有)\s*(温度|压力)/.exec(t);
  if(pair && !/变送|控制|调节/.test(t)){
    codes.unshift(...pair.slice(1).map(variable=>variable==='温度'?'TI':'PI'));
  }else if(/显示|指示/.test(t)&&!/变送|控制|调节/.test(t)){
    if(t.includes('温度'))codes.push('TI');
    if(t.includes('压力'))codes.push('PI');
  }
  return [...new Set(codes)];
}
function segments(layout){
  return ['edges','annotations','port_leads','control_leads','control_signals'].flatMap(k=>(layout[k]||[]).flatMap(e=>e.points.slice(1).map(([x,y],i)=>[e.id,{x:e.points[i][0],y:e.points[i][1]},{x,y}])));
}
function intersects(a,b,pad=5){
  return a[0]<b[0]+b[2]+pad&&a[0]+a[2]+pad>b[0]&&a[1]<b[1]+b[3]+pad&&a[1]+a[3]+pad>b[1];
}
function instrumentPlacement(layout,sid,reserved=[],end=''){
  const route=layout?.edges.find(e=>e.id==='stream:'+sid);
  if(!route)return null;
  const obstacles=[...layout.nodes,...layout.labels].map(n=>n.bbox).concat(reserved);
  const lines=segments(layout);
  const lengths=route.points.slice(1).map(([x,y],i)=>Math.hypot(x-route.points[i][0],y-route.points[i][1]));
  const total=lengths.reduce((a,b)=>a+b,0);
  const desired=end==='from'?.27:end==='to'?.73:.5;
  let best=null,prior=0;
  for(const [i,len] of lengths.entries()){
    const [x,y]=route.points[i], [nx,ny]=route.points[i+1];
    for(let n=24;n<=len-24;n+=8){
      const tx=x+(nx-x)*n/len,ty=y+(ny-y)*n/len,distance=(prior+n)/total;
      for(const offset of [94,-94,136,-136,182,-182,230,-230]){
        const score=Math.abs(distance-desired)*100+Math.abs(offset)/6;
        if(best&&best.score<=score)continue;
        const cx=tx-(ny-y)*offset/len,cy=ty+(nx-x)*offset/len;
        const box=[cx-70,cy-32,140,103];
        const lead=[Math.min(cx,tx)-3,Math.min(cy,ty)-3,Math.abs(cx-tx)+6,Math.abs(cy-ty)+6];
        if(obstacles.some(o=>intersects(box,o)||intersects(lead,o)))continue;
        const hit=([l,t,w,h],a,b)=>segmentHits(a,b,{x:l-3,y:t-3,w:w+6,h:h+6});
        if(lines.some(([id,a,b])=>hit(box,a,b)||(id!==route.id&&hit(lead,a,b))))continue;
        best={distance,offset,score,boxes:[box,lead]};
      }
    }
    prior+=len;
  }
  return best;
}
// Work in drawing coordinates. The server only uses candidates measured on the
// actual symbol. No guessed process nozzle, shell/tube assignment or new pipe.
function bodyPlacement(layout,unit,reserved,text){
  const owner=layout?.nodes.find(n=>n.id==='unit:'+unit.id);
  if(!owner?.taps?.length)return null;
  const lines=segments(layout);
  const obstacles=layout.nodes.filter(n=>n!==owner).concat(layout.labels).map(n=>n.bbox).concat(reserved);
  const sides=/左侧|左边|左上|左下/.test(text)?['left']:/右侧|右边|右上|右下/.test(text)?['right']:
    /底部|下侧/.test(text)?['bottom']:/顶部|上侧/.test(text)?['top']:['right','left','top','bottom'];
  const hit=([x,y,w,h],a,b)=>segmentHits(a,b,{x:x-3,y:y-3,w:w+6,h:h+6});
  const below=/左下|右下|下方|底部|下侧/.test(text);
  // Try the upper shoulders first. A lower tap must stay clear of the
  // equipment name, even when the current auto-label pass has moved it.
  for(const f of (below?[.88,.7]:[.12,.3,.88,.7,.5])){
    for(const [offset,rise] of [[110,108],[117,148],[100,190],[145,94],[160,148],[195,165],[110,70]]){
      for(const side of sides){
        const tap=owner.taps.find(t=>t.side===side&&t.fraction===f);
        if(!tap||(!below&&side==='bottom')||(f<.5&&side==='bottom')||(f>.5&&side==='top'))continue;
        const horizontal=side==='right'||side==='left';
        const dx=horizontal?(side==='right'?offset:-offset):(f>.5?offset:-offset);
        const dy=horizontal?(f>.5||below?rise:-rise):(side==='top'?-rise:rise);
        if(/右上|左上|上方/.test(text)&&dy>0)continue;
        const p={x:tap.x+dx,y:tap.y+dy};
        const box=[p.x-56,p.y-(dy<0?43:31),112,76];
        const lead=[Math.min(p.x,tap.x)-2,Math.min(p.y,tap.y)-2,Math.abs(dx)+4,Math.abs(dy)+4];
        if(intersects(box,owner.bbox)||obstacles.some(b=>intersects(box,b)||hit(b,tap,p)))continue;
        if(lines.some(([,a,b])=>hit(box,a,b)||hit(lead,a,b)))continue;
        return {anchor:{unit_id:unit.id,side,fraction:f,dx,dy},boxes:[box,lead]};
      }
    }
  }
  return null;
}
function propose({group,text,answers,ctx,last,selected,reserved,rows,matches,pick,ask,caption}){
  const {model,layout}=ctx, items=ctx.pid?.items||[];
  const reply=answers.tap||'';
  if(/不要|取消|删除|移除|不加|撤销/.test(reply))return {question:ask('tap','本次未添加仪表。可放弃提案或重新指定测点。')};
  const t=text+' '+reply;
  const units=matches(t,model.units);
  const chosen=pick(model.units,answers.unit);
  const specified=matches(t,model.streams.map(s=>({id:s.id,tag:s.tag})));
  const unknown=(t.match(/\b[a-z]+-\d+[a-z]*\b/ig)||[]).filter(tag=>!matches(tag,[...model.units,...model.streams,...items]).length);
  if(unknown.length)return {question:ask('clause','当前图中没有 '+unknown.join('、')+'，请核对位号后重述该项。')};
  const fallback=last||selected;
  const unit=chosen||(units.length===1?units[0]:null)||(!units.length&&!specified.length&&fallback?.kind==='unit'&&!/泵|罐|冷却器|换热器/.test(text)?fallback:null);
  if(!unit&&!specified.length&&!answers.stream){
    const candidates=units.length?units:model.units.filter(x=>!text.includes('泵')||x.type==='pump');
    return {question:ask('unit','在哪台设备上增加仪表？',candidates)};
  }
  if(!chosen&&units.length>1)return {question:ask('unit','多个设备匹配，请选择要增加仪表的设备。',units)};
  const edges=model.streams.filter(s=>!unit||[s.from,s.to].some(p=>p?.unit_id===unit.id));
  const ends=s=>s.from?.unit_id===unit?.id?'from':'to';
  if(!unit&&specified.length===1&&!edges.some(e=>e.id===specified[0].id))
    return {question:ask('clause','未找到关联物流，请明确测点。')};
  const active=items.filter(x=>x.kind==='instrument'&&x.status!=='rejected'&&(x.equipment_anchor?x.equipment_anchor.unit_id===unit?.id:(unit?edges:specified).some(e=>e.id===x.stream_id)));
  const who=unit?caption(unit):specified.map(caption).join('、');
  const existing=active.map(x=>{
    const s=edges.find(e=>e.id===x.stream_id);
    return (x.equipment_anchor?'设备本体':s?.tag||s?.id||unit?.tag)+' 已有 '+(x.tag||x.function)+(x.status==='confirmed'?'（已确认）':'（待确认）');
  }).join('，');
  const lead=who+'。'+(existing?existing+'。':'');
  const out=/出口|出料|排出/.test(t),input=/入口|进口|进料口/.test(t);
  const codes=codeOf(t);
  const explicitBody=/本体|罐体|塔身|塔体|壳体|设备上/.test(t);
  if(explicitBody&&(input||out))return {question:ask('clause','本体和管口是不同测点，请分开描述。')};
  if(codes.length>1&&(!codes.every(c=>['TI','PI'].includes(c))||/分别|或者|二选一|只加|一体/.test(t)))
    return {question:ask('clause','请分别说明各个仪表的测量位置和功能。')};
  const indicators=codes.length&&codes.every(c=>['TI','PI'].includes(c));
  const body=explicitBody||!!(unit&&indicators&&!specified.length&&!out&&!input&&!answers.stream&&!/管线|管道|物流|进出口/.test(t));
  if(body&&!unit)return {question:ask('unit','请指定本体测点所在的设备。',model.units)};
  const pool=edges.filter(s=>!unit||(!out&&!input)||(out!==input&&ends(s)===(out?'from':'to')));
  let stream=pick(pool,answers.stream)||(specified.length===1?pool.find(s=>s.id===specified[0].id):
    !specified.length&&pool.length===1&&(input||out)?pool[0]:null);
  if(!stream&&(specified.length||out||input||answers.stream))return {question:ask('stream',lead+'测点与接管未唯一对应，请选择关联物流。',pool)};
  const opts=[];
  const addOption=label=>opts.push({value:label,label});
  if(unit&&!specified.length&&!input&&!out&&!codes.length&&!/管线|管道|物流|进出口/.test(t)){
    for(const suffix of ['温度指示 TI','压力指示 PI','温度和压力指示'])addOption('本体 '+suffix);
  }
  if(!body||!codes.length){
    const variable=t.match(/温度|压力|流量|液位/)?.[0];
    const choices=codes.length?[codes]:variable?Object.keys(names).filter(k=>names[k].startsWith(variable)).map(c=>[c]):
        (stream?['TI','PI','FI','LI']:['TI','PI']).map(c=>[c]);
    for(const s of stream?[stream]:edges)for(const choice of choices){
      addOption((unit?(ends(s)==='from'?'出口 ':'入口 '):'')+(s.tag||s.id)+' 另加 '+choice.map(c=>names[c]+' '+c).join('、'));
    }
  }
  if(!codes.length||(!body&&!stream))return {question:{field:'tap',prompt:lead+(!stream&&!codes.length?'要在哪个测点增加哪种仪表？':!stream?'请指定测点。':'请指定仪表功能，例如温度指示 TI 或压力指示 PI。'),options:opts.slice(0,12)}};
  if(body&&!stream&&!layout?.nodes?.some(n=>n.id==='unit:'+unit.id&&n.taps?.length)){
    return {question:ask('tap',lead+'请在编辑总图显示设备轮廓。如需连接管线，请给出物流位号。')};
  }
  if(body&&!stream){
    // A stream is required by the existing data contract for indexing only.
    // Multiple process sides cannot be distinguished from the unit ID alone.
    const outlets=edges.filter(s=>ends(s)==='from');
    if(edges.length===1)stream=edges[0];
    else if(edges.length===2&&outlets.length===1)stream=outlets[0];
    else return {question:ask('tap',lead+'请注明本体测点对应的参考物流位号，测点仍连接设备。',edges.map(s=>({id:'本体 '+(s.tag||s.id),name:'本体 · 参考 '+caption(s)})))};
  }
  const same=active.filter(x=>codes.includes(x.symbol_code)&&(body?x.equipment_anchor?.unit_id===unit.id:!x.equipment_anchor&&x.stream_id===stream.id));
  if(same.length&&!/另加|另增|再加|独立|仍然增加/.test(t)){
    const label=(body?'本体 ':(stream.tag||stream.id)+' ')+'另加独立'+codes.map(c=>names[c]+' '+c).join('、');
    return {question:{field:'tap',prompt:lead+'该位置已有同类仪表，是否另加独立测点？',options:[{value:label,label}]}};
  }
  const taken=[...items,...(ctx.pid?.utilities||[]),...model.units,...model.streams,...rows].map(x=>x.tag).filter(Boolean);
  const numbers=taken.map(v=>/^[A-Z]+-(\d+)$/i.exec(v)).filter(Boolean).map(m=>+m[1]).filter(Number.isSafeInteger);
  const base=Math.max(0,...numbers);
  const proposals=[],boxes=[];
  for(const [index,code] of codes.entries()){
    const key=group+index*10; // Up to ten clauses. Each second instrument has its own atomic group.
    if(ctx.excluded?.includes(key))continue;
    const blocked=reserved.concat(boxes);
    const pos=body?bodyPlacement(layout,unit,blocked,t):instrumentPlacement(layout,stream.id,blocked,unit?ends(stream):'');
    if(!pos)return {question:{field:'placement',prompt:lead+(body?'当前设备轮廓附近没有可避让的位置，请调整布局后重试。':layout?'该管线没有可避让的仪表和引线位置。':'请在编辑总图中显示全部图层。'),options:[{label:'重新检查布局',value:'retry'}]}};
    boxes.push(...pos.boxes);
    proposals.push({key,stream,unit,code,tag:code+'-'+(base+1+index),description:names[code],pos,anchor:pos.anchor||null,existing});
  }
  reserved.push(...boxes);
  return {proposals,unit};
}
module.exports={isAdd,codeOf,preserve,propose,instrumentPlacement,intersects,names};
