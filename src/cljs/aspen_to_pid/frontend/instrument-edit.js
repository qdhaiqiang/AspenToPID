/* Resolve the process tap first. Only the renderer supplies screen geometry. */
const {segmentHits}=require('./auto-labels.js');
const names={TI:'温度指示',PI:'压力指示',FI:'流量指示',LI:'液位指示',TT:'温度变送',PT:'压力变送',FT:'流量变送',LT:'液位变送',TIC:'温度指示控制',PIC:'压力指示控制',FIC:'流量指示控制',LIC:'液位指示控制'};
const cue=/(?:加|装|增设)(?:一?[个只块台])?表(?:[。！!\s]|$)|仪表|测点|温度计|压力表|流量计|液位计|温度指示|压力指示|流量指示|液位指示|变送器|\b[TPLF](?:IC?|T)\b/i;
const isAdd=t=>cue.test(t)&&/增|加|装|布置|设置|设一|放/.test(t);
const preserve=t=>/^(?:保留|不改|不要改|别改)(?:原有?|已有)?(?:控制)?(?:回路|信号|控制关系|接管|管线)$/.test(t);
function codeOf(t){
  const codes=[...t.toUpperCase().matchAll(/\b([TPLF](?:IC?|T))\b(?!-\d)/g)].map(m=>m[1]);
  for(const m of t.matchAll(/(温度|压力|流量|液位)(指示控制|变送器?|指示|计|表)/g)){
    codes.push(({温度:'T',压力:'P',流量:'F',液位:'L'})[m[1]]+(m[2].includes('控制')?'IC':m[2].startsWith('变送')?'T':'I'));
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
function propose({text,answers,ctx,last,selected,reserved,rows,matches,pick,ask,caption}){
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
    return (s?.tag||s?.id||unit?.tag)+' 已有 '+(x.tag||x.function)+(x.status==='confirmed'?'（已确认）':'（待确认）');
  }).join('，');
  const lead=who+'。'+(existing?existing+'。':'');
  const out=/出口|出料|排出/.test(t),input=/入口|进口|进料口/.test(t);
  const body=/设备本体|本体测点|罐体|塔身/.test(t);
  if(body&&(!unit||!specified.length))return {question:ask('tap',lead+'设备本体测点须提供有关联依据的物流位号，不能按距离推断。')};
  const pool=edges.filter(s=>!unit||(!out&&!input)||(out!==input&&ends(s)===(out?'from':'to')));
  const stream=pick(pool,answers.stream)||(specified.length===1?pool.find(s=>s.id===specified[0].id):
    !specified.length&&pool.length===1&&(input||out)?pool[0]:null);
  if(!stream&&(specified.length||out||input||answers.stream))return {question:ask('stream',lead+'测点与接管未唯一对应，请选择关联物流。',pool)};
  const codes=codeOf(t),code=codes.length===1?codes[0]:null;
  const opts=[];
  if(codes.length>1)return {question:ask('clause','检测到多种仪表，请分别说明每个测点和仪表功能。')};
  const measured=t.match(/温度|压力|流量|液位/)?.[0];
  for(const s of stream?[stream]:edges){
    for(const c of code?[code]:(measured?Object.keys(names).filter(k=>names[k].startsWith(measured)):stream?['TI','PI','FI','LI']:['TI','PI'])){
      const label=(unit&&!body?(ends(s)==='from'?'出口 ':'入口 '):'')+(s.tag||s.id)+' 另加 '+names[c]+' '+c;
      opts.push({value:label,label});
    }
  }
  if(!code||!stream)return {question:{field:'tap',prompt:lead+(!stream&&!code?'要在哪个测点增加哪种仪表？':!stream?'请指定测点。':'请指定仪表功能，例如温度指示 TI 或压力指示 PI。'),options:opts.slice(0,12)}};
  if(active.some(x=>x.stream_id===stream.id&&x.symbol_code===code)&&!/另加|另增|再加|独立|仍然增加/.test(t))
    return {question:{field:'tap',prompt:lead+'同一物流已有该类仪表，是否另加独立测点？',options:opts}};
  const pos=body?{distance:0,offset:0,boxes:[]}:instrumentPlacement(layout,stream.id,reserved,unit?ends(stream):'');
  if(!pos)return {question:{field:'placement',prompt:lead+(layout?'该管线没有可避让的仪表和引线位置。':'请在编辑总图中显示全部图层。'),options:[{label:'重新检查布局',value:'retry'}]}};
  reserved.push(...pos.boxes);
  const taken=[...items,...(ctx.pid?.utilities||[]),...model.units,...model.streams,...rows].map(x=>x.tag).filter(Boolean);
  const numbers=taken.map(v=>/^[A-Z]+-(\d{1,5})$/i.exec(v)).filter(Boolean).map(m=>+m[1]);
  const tag=numbers.length?code+'-'+(Math.max(...numbers)+1):null;
  const side=/左侧|左边/.test(t)?'left':/右侧|右边/.test(t)?'right':/底部|下侧/.test(t)?'bottom':'top';
  const shift={left:[-115,0],right:[115,0],top:[0,-100],bottom:[0,100]}[side];
  const anchor=body&&unit?{unit_id:unit.id,side,fraction:.5,dx:shift[0],dy:shift[1]}:null;
  return {stream,unit,code,tag,description:names[code],pos,anchor,existing};
}
module.exports={isAdd,preserve,propose,instrumentPlacement,intersects,names};
