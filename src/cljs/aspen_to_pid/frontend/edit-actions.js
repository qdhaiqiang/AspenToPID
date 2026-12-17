/* Translate reviewed language into references to the current drawing. The model
 * classifies each clause; names, symbols and stream IDs come from user text and
 * the drawing. Nothing in this module changes the drawing. */
const instruments=require('./instrument-edit.js');
const {segmentHits}=require('./auto-labels.js');
const normalize = value => String(value ?? '').normalize('NFKC').trim().toLowerCase();
const renameCue = /名称|名字|命名|更名|改名|重命名|改叫|叫做?|称为/;
const symbolCue = /图例|图标|符号/;
const addCue = /加装|增设|新增|添加|加上|加(?:入|个|一|只|台|设)?|安装|装(?:一|个|上)?|设置/;
const valveTypes = ['调节阀','控制阀','截止阀','切断阀','止回阀','球阀','蝶阀','闸阀','隔离阀','针型阀','旋塞阀','阀门'];
const administrative = /删除|移除|取消|不要|不必|不再|禁止|撤销/;
const actionLead = /^(?:再|也|顺便|帮|检查|看|向|往|请|把|将|给|为|在|对|改|换|移|调|加|装|绑|连|接|设|用|别|去|删|保|让|保留|标|更|选|使|不|阀门|图例|另)/;
const connectors = /^(同时|并且|然后|接着|另外|顺便|还要|而且|以及|也要|还请|和(?=把|将|给|换|改|绑定)|并|再)/;
const quoteEnd = {'“':'”','「':'」','『':'』','"':'"'};

function splitInstructions(input) {
  const result=[];
  let part='', quote='';
  const flush=()=>{ if(part.trim()) result.push(part.trim()); part=''; };
  for(let i=0;i<input.length;i++){
    const c=input[i];
    if(quote){part+=c;if(c===quote)quote='';continue;}
    if(quoteEnd[c]){quote=quoteEnd[c];part+=c;continue;}
    if(/[，,。；;！？!?\n]/u.test(c)){
      if(/[，,]/.test(c)&&/\d$/.test(part.trimEnd())&&/^\s*[+-]?\d/.test(input.slice(i+1))){part+=c;continue;}
      if(/[；;]/.test(c)&&/折点/.test(part)&&/^\s*[+-]?\d/.test(input.slice(i+1))){part+=c;continue;}
      flush();continue;
    }
    const remaining=input.slice(i);
    // Users often omit punctuation between a supplied name and the next edit.
    if (/^(?:把|将)?(?:图例|图标|符号)(?:更换|改|换|用|设|替换)/.test(remaining) && newName(part)) flush();
    if(remaining.startsWith('同时')&&/(选中|框选)的?设备$/.test(part.trim())){part+='同时';i++;continue;}
    const match=remaining.match(connectors);
    if(match && (part.trim()||result.length)){
      const rest=input.slice(i+match[0].length).trimStart();
      if(actionLead.test(rest)||!["再","并","和"].includes(match[0])){
        flush();i+=match[0].length-1;continue;
      }
    }
    part+=c;
  }
  flush();
  return {clauses:result,unclosed:!!quote};
}

function localKind(text) {
  if(administrative.test(text)) return 'unknown';
  if(instruments.isAdd(text))return 'instrument';
  if(text.includes('阀') && addCue.test(text)) return 'valve';
  if(/绑(?:定|到|在)|挂(?:到|在)|关联到/.test(text)) return 'bind';
  if(symbolCue.test(text) || /换成|换为|替换成/.test(text)) return 'symbol';
  if(renameCue.test(text) || /改(?:成|为)/.test(text)) return 'rename';
  return 'unknown';
}
function relativePlacement(text) {
  const match = text.trim().match(/^(?:请\s*)?(?:把|将)?\s*(?:设备\s*)?([^，,。；;！？!?\n]+?)\s*(?:移动到|移到|移至|挪到|放到|放在|摆在|调整到)\s*(?:设备\s*)?([^，,。；;！？!?\n]+?)\s*(?:的\s*)?(?:正\s*)?(上方|下方|左方|右方|左侧|右侧|左边|右边|上面|下面)\s*[。！!]?$/u);
  if (!match || renameCue.test(text) || symbolCue.test(text) || administrative.test(text)) return null;
  const [, target, reference, side] = match;
  const direction = {上:'above', 下:'below', 左:'left', 右:'right'}[side[0]];
  return {target:target.trim(), reference:reference.trim(), direction};
}

function handles(text) {
  if(!text) return false;
  if(instruments.isAdd(text))return true;
  if(relativePlacement(text)) return false;
  const clauses = splitInstructions(text).clauses;
  // The original editor validates coordinates, tag changes and process data.
  if(!renameCue.test(text) && !symbolCue.test(text) && !text.includes('阀') &&
     /折点|走线|布线|图面文字|图面线条|绘制|画线|位号|温度|压力|流量|增加设备|新增设备|新增物流|添加设备|添加物流|删除|移除|重连|连接点|对齐|等间距|平移|移动|挪|紧挨|靠近|旁边|标签/.test(text)) return false;
  return clauses.length > 0;
}
function nameValue(raw) {
  const s=String(raw||'').trim(), close=quoteEnd[s[0]];
  if(close) {
    const end=s.indexOf(close,1);
    return end===s.length-1 && end>1 && end<=101 ? s.slice(1,end).trim() : '';
  }
  if(!s || s.length>100 || /(?:添加|增加|新增|装上|加一|加个).*(?:阀|仪表|测点)|(?:加|换|设置)(?:调节阀|截止阀|仪表)|[，,。；;！？!?“”「」『』"\n]|同时|并且|然后|接着|另外|顺便|还要|也要|并(?=把|将|给|换|改|加|移|绑|检查)|再(?=把|将|给|换|改|加|移|绑|帮|看|检查|向|往)|换图例|图例(?:换|改)|绑定到|向[左右上下]移/.test(s)) return '';
  return s;
}
function newName(clause) {
  const cue=clause.match(/重命名|改名|更名|命名|名字|名称|改叫|叫做?|称为|改成|改为/);
  if(!cue) return '';
  const tail=clause.slice(cue.index+cue[0].length).trim();
  const setter=/^(?:修改为|改成|改为|改叫|换成|设成|设为|设置为|变成|叫做|叫作|叫|为|成|是)\s*/;
  if(/^(?:名字|名称)$/.test(cue[0]) && !setter.test(tail)) return '';
  const value=tail.replace(setter,'').trim();
  return /^(?:一下|换一下|改一下|什么|待会再说|你看着办|好听一点)$/.test(value) ? '' : nameValue(value);
}
function identifiers(text,item) {
  const t=normalize(text);
  const simple=item.name?.replace(/[（(](?:假设|候选|待确认)[）)]$/,'');
  return [item.id,item.tag,item.name,...(simple&&simple!==item.name&&simple.length>=2?[simple]:[]),...(item.aliases||[])].filter(Boolean).filter(v=>{
    const n=normalize(v);
    if(/^[a-z0-9._-]+$/i.test(n))return t.split(/[^a-z0-9._-]+/).includes(n);
    return t.includes(n);
  });
}
function matches(text,items){
  const hits=items.map(x=>({x,keys:identifiers(text,x)})).filter(v=>v.keys.length);
  return hits.filter(v=>v.keys.some(k=>!hits.some(o=>o!==v && o.keys.some(s=>s!==k&&normalize(s).includes(normalize(k)))))).map(v=>v.x);
}
function pick(items,answer){
  const a=normalize(answer);
  if(!a)return null;
  const ids=items.filter(x=>normalize(x.id)===a || (x.kind && normalize(x.kind+':'+x.id)===a));
  if(ids.length===1)return ids[0];
  const names=items.filter(x=>[x.tag,x.name].filter(Boolean).some(v=>normalize(v)===a));
  return names.length===1 ? names[0] : null;
}
const caption=x=>[x.tag,x.name].filter(Boolean).join(' · ')||x.id;
const ask=(field,prompt,items=[])=>({field,prompt,options:items.map(x=>({value:field==='target' && x.kind ? x.kind+':'+x.id : x.id,label:caption(x)}))});
function entityTarget(text,entities,answers,last,selected){
  const source=text.split(/名称|名字|改名|更名|重命名|命名|改叫|叫做?|称为|图例|图标|符号|换成|换为|替换成|改成|改为/)[0];
  let hits=matches(source,entities);
  const answer=pick(entities,answers.target);
  if(answers.target) {
    if(answer && (!hits.length || hits.some(x=>x.id===answer.id))) return {entity:answer};
    return {question:ask('target','当前图中要修改哪个对象？请选择其位号。',hits.length?hits:entities)};
  }
  const statedTag=/[A-Za-z]+-\d+/.test(source);
  if(statedTag && !hits.length) return {question:ask('target','图中没有这个位号，要修改哪个对象？',entities)};
  if(hits.length===1)return {entity:hits[0]};
  const generic=source.match(/冷凝器|换热器|泵|精馏塔|储罐|回流罐|管线|物流/);
  if(!hits.length && generic)hits=entities.filter(x=>x.kind==='unit' && x.name?.includes(generic[0]));
  if(hits.length===1)return {entity:hits[0]};
  if(!hits.length && !generic && /^(?:把|将|请|给|将其|它的?|该设备的?|这个设备的?|其|并|换|改|使用|图例|名字|名称|符号|用|选|设|$)*\s*$/.test(source.trim())){
    const fallback=last||selected;
    if(fallback && entities.some(x=>x.id===fallback.id && x.kind===fallback.kind)) return {entity:fallback};
  }
  return {question:ask('target','要修改哪一个对象？请选择或输入设备、物流的位号。',hits.length?hits:entities)};
}
function resolveSymbol(text,unit,ctx,answer){
  const all=ctx.symbols.filter(x=>x.kind===unit.type);
  const explicit=pick(all,answer);
  if(explicit)return {symbol:explicit};
  if(answer)return {question:ask('symbol','请输入图例的完整名称，或从适用图例中选择。',all)};
  const hits=matches(text,all);
  const customer=hits.filter(x=>x.customer);
  const best=customer.length?customer:hits;
  if(best.length===1)return {symbol:best[0]};
  return {question:ask('symbol',best.length?'有多个同名图例，要使用哪一个？':'这台设备要换成哪个图例？请选择与设备类型相符的图例。',best.length?best:all)};
}
function resolveStream(text,model,answer){
  const units=matches(text,model.units);
  const onOutlet=/出口|排出|出料/.test(text), onInlet=/入口|吸入|进料口/.test(text);
  // Endpoints constrain the match even when a conflicting line number is supplied.
  let pool=model.streams;
  if(units.length===1 && (onOutlet!==onInlet)){
    const end=onOutlet?'from':'to';pool=pool.filter(s=>s[end]?.unit_id===units[0].id);
  }
  const explicit=model.streams.filter(s=>identifiers(text,{id:s.id,tag:s.tag}).length);
  if(!answer&&((onOutlet&&onInlet)||(/\b[a-z]+-\d+\b/i.test(text)&&
      (text.match(/\b[a-z]+-\d+\b/ig)||[]).some(tag=>!matches(tag,[...model.units,...model.streams]).length))))
    return {question:ask('stream','未能核对设备位号或流向，请指定关联物流。',pool)};
  const chosen=pick(pool,answer);
  if(chosen)return {stream:chosen};
  if(answer || explicit.length>1 || (explicit.length===1 && !pool.includes(explicit[0])) ||
      (!explicit.length && /S-\d+/i.test(text)))
    return {question:ask('stream','给出的管线与图中接管无法唯一对应，要绑定哪条管线？',pool)};
  if(units.length>1 && (onOutlet || onInlet))
    return {question:ask('stream','这句话涉及多个设备，要绑定哪条管线？',pool)};
  if(explicit.length===1 && pool.includes(explicit[0]))return {stream:explicit[0]};
  const strips=text.replace(/(?:回流|进料|出料|原料)泵/g,'泵');
  const hits=matches(strips,pool);
  if(hits.length===1)return {stream:hits[0]};
  if(pool.length===1 && units.length===1 && (onOutlet!==onInlet))return {stream:pool[0]};
  return {question:ask('stream','这个阀门要绑定哪条工艺物流？请选择管线或输入物流位号。',hits.length?hits:pool)};
}
// The review capture has measured labels, equipment bounds and every line
// in one coordinate system. Save only the fraction of the original stream.
function valvePlacement(layout,streamId,description,reserved) {
  const edgeId='stream:'+streamId;
  const route=layout.edges.find(e=>e.id===edgeId);
  if(!route) return null;
  const obstacles=[...layout.nodes,...layout.labels].map(x=>x.bbox).filter(b=>b[2]>0 && b[3]>0).concat(reserved);
  const lines=[...layout.edges,...(layout.annotations||[]),...(layout.port_leads||[]),
    ...(layout.control_leads||[]),...(layout.control_signals||[])];
  const segments=lines.flatMap(e=>e.points.slice(1).map(([x,y],i)=>({
    owner:e.id,a:{x:e.points[i][0],y:e.points[i][1]},b:{x,y}
  })));
  const lengths=route.points.slice(1).map(([x,y],i)=>Math.hypot(x-route.points[i][0],y-route.points[i][1]));
  const total=lengths.reduce((a,b)=>a+b,0);
  const width=[...description+' · 待确认'].reduce((w,c)=>w+(/[^\x00-\x7F]/.test(c)?10:6),8);
  let best=null, prior=0;
  for(let i=0;i<lengths.length;i++){
    const length=lengths[i], [x,y]=route.points[i], [nx,ny]=route.points[i+1];
    const vertical=Math.abs(ny-y)>Math.abs(nx-x);
    // Leave half the valve body plus clearance on each side of a bend.
    const margin=35;
    if(length>=2*margin){
      const count=Math.max(1,Math.ceil((length-2*margin)/8));
      for(let n=0;n<=count;n++){
        const along=margin+(length-2*margin)*n/count, fraction=along/length;
        const cx=x+(nx-x)*fraction, cy=y+(ny-y)*fraction;
        const body=[cx-28,cy-28,56,56];
        const label=vertical?[cx+34,cy-7,width,14]:[cx-width/2,cy+29,width,14];
        const boxes=[body,label];
        const gap=(a,b)=>Math.hypot(Math.max(0,b[0]-a[0]-a[2],a[0]-b[0]-b[2]),
                                     Math.max(0,b[1]-a[1]-a[3],a[1]-b[1]-b[3]));
        let clearance=Math.min(along-28,length-along-28);
        for(const box of boxes) for(const obstacle of obstacles) clearance=Math.min(clearance,gap(box,obstacle));
        if(clearance<6)continue;
        const collides=segments.some(({owner,a,b})=>boxes.some((box,index)=>{
          if(index===0 && owner===edgeId)return false;
          const [left,top,w,h]=box;
          return segmentHits(a,b,{x:left-2,y:top-2,w:w+4,h:h+4});
        }));
        if(collides)continue;
        const distance=(prior+along)/total;
        const score=Math.min(clearance,80)-Math.abs(distance-.5)*8;
        if(!best || score>best.score)best={distance,score,boxes};
      }
    }
    prior+=length;
  }
  return best;
}
function makePlan(clauses,kinds,answers,ctx) {
  ctx={...ctx};
  const rows=[],questions=[];const entities=[...ctx.model.units.map(x=>({...x,kind:'unit'})),...ctx.model.streams.map(x=>({...x,kind:'stream'}))];
  const symbolsByUnit=new Map(), reserved=[];
  let last=null;
  const selected=entities.find(x=>x.id===ctx.selected?.id&&x.kind===ctx.selected.kind);
  for(let i=0;i<clauses.length;i++){
    if(ctx.excluded?.includes(i)&&localKind(clauses[i])!=='instrument'){
      if(localKind(clauses[i])==='valve'&&localKind(clauses[i+1]||'')==='bind')i++;
      continue;
    }
    const clause=clauses[i], a=answers[i]||{}, intent=localKind(clause);
    // A literal rename, symbol replacement or valve installation takes precedence
    // over a conflicting classification. An unclear sentence still needs a reply.
    const question=q=>questions.push({...q,index:i,clause});
    const suggested=kinds[i];
    const suggestion=ctx.hints?.[i];
    const inferred=suggestion?.target&&entities.find(x=>x.id===suggestion.target);
    if(!a.target&&inferred&&/该设备|这个|选中|^它/.test(clause)&&selected&&inferred.id!==selected.id&&!last){
      question(ask('target','建议目标与当前选择不一致，请明确设备位号。',entities));continue;
    }
    const implied={rename:/叫|称|标为|命名/,symbol:/外形|画法|轮廓|图形/,valve:/阀/,bind:/挂|绑|关联|接到/};
    const kind = administrative.test(clause) ? 'unknown' : intent !== 'unknown' ? intent :
      implied[suggested]?.test(clause) ? suggested : 'unknown';
    if(instruments.preserve(clause)&&clauses.length>1)continue;
    if(/不要|不准|禁止|不必|不再|别改|别加|不加|勿加|不要动|取消/.test(clause)){
      question(ask('clause','已停止这项操作。请明确需要保留的对象，或放弃提案。'));continue;
    }
    if(ctx.extra){
      try{
        const row=ctx.extra(clause,ctx,last,matches);
        if(row){
          if((row.op==='add'||row.op==='delete')&&row.kind!=='annotation'){
            const collection=row.kind==='unit'?'units':'streams';
            const values=ctx.model[collection];
            ctx.model={...ctx.model,[collection]:row.op==='add'?[...values,row.payload.after]:values.filter(x=>x.id!==row.id)};
            if(row.op==='add')entities.push({...row.payload.after,kind:row.kind});
            else {
              const index=entities.findIndex(x=>x.id===row.id&&x.kind===row.kind);
              if(index>=0)entities.splice(index,1);
              if(last?.id===row.id)last=null;
            }
          }
          const target=entities.find(x=>x.id===row.id&&x.kind===row.kind);
          if(target)last=target;
          rows.push({...row,key:i});continue;
        }
      }catch(err){question(ask('clause',err.message));continue;}
    }
    if(kind==='instrument'){
      const r=instruments.propose({group:i,text:clause,answers:a,ctx,last,selected,reserved,rows,matches,pick,ask,caption});
      if(r.question){question(r.question);continue;}
      if(r.unit)last={...r.unit,kind:'unit'};
      for(const {key,stream,unit,code,tag,description,pos,anchor,existing} of r.proposals){
        const location=anchor?(unit.tag||unit.name||unit.id)+' 本体':
          (unit?(unit.tag||unit.name||unit.id)+(stream.from?.unit_id===unit.id?' 出口 ':' 入口 '):'')+(stream.tag||stream.id);
        rows.push({op:'instrument',key,title:'新增仪表',target:tag,code,tag,description,location,
          before:'',after:description+'（候选，待审核）',existing});
        rows.push({op:'bind',key,title:anchor?'绑定设备测点':'绑定管线',target:tag,stream:stream.id,
          distance:pos.distance,offset:pos.offset,anchor,after:anchor?location:caption(stream),
          connection:anchor?'参考物流 '+(stream.tag||stream.id):unit?caption(unit):caption(stream),
          from:stream.from?.unit_id||stream.from?.junction_id,to:stream.to?.unit_id||stream.to?.junction_id});
      }
    }else if(kind==='rename'||kind==='symbol'){
      const scope=kind==='symbol'||/^(?:请)?(?:把|将)?\s*设备/.test(clause)?'unit':
        /^(?:请)?(?:把|将)?\s*物流/.test(clause)?'stream':null;
      const pool=scope ? entities.filter(x=>x.kind===scope) : entities;
      const hit=entityTarget(clause,pool,a,last?.kind==='unit'||kind==='rename'?last:null,selected);
      if(hit.question){question(hit.question);last=null;continue;}
      const x=hit.entity;last=x;
      if(kind==='rename'){
        const name=a.name?nameValue(a.name):newName(clause);
        if(!name||name===x.name){question(ask('name','新名称具体是什么？请只填写名称。'));continue;}
        rows.push({op:'rename',key:i,kind:x.kind,id:x.id,title:'修改名称',target:caption(x),before:x.name,after:name});
        x.aliases=[...(x.aliases||[]),x.name];
        x.name=name;
      }else{
        const resolved=resolveSymbol(clause,x,ctx,a.symbol);
        if(resolved.question){question(resolved.question);continue;}
        const binding=symbolsByUnit.get(x.id)||ctx.model.drawing_rules?.unit_symbols?.[x.id]?.symbol_id||ctx.mapping[x.type];
        const old=ctx.symbols.find(s=>s.id===binding);
        rows.push({op:'symbol',key:i,id:x.id,symbol:resolved.symbol.id,title:'更换设备图例',target:caption(x),before:old?.name||'类型默认图例',after:resolved.symbol.name});
        symbolsByUnit.set(x.id,resolved.symbol.id);
      }
    }else if(kind==='valve'){
      const next=clauses[i+1] || '';
      const bind=(localKind(next)==='bind' || (kinds[i+1]==='bind'&&implied.bind.test(next))) && !administrative.test(next) ? next : '';
      const type=valveTypes.find(v=>clause.includes(v)) || (/(?:加|装|安装|放|增设|设置|新增|增加|添加)(?:上|入)?(?:一[个只台]?|个|只)?\s*阀(?:门)?(?:$|[在到并，,\s])/.test(clause)?'阀门':null);
      if(!type){question(ask('clause','要新增什么阀门？请注明阀门和管线。'));continue;}
      if(/(?:同一|它|该设备|其)(?:的)?(?:出口|入口)/.test(clause)&&!(last||selected)){
        question(ask('clause','请明确阀门对应的设备位号和入口或出口。'));continue;
      }
      const relativeTo=last||selected;
      const located=relativeTo?.kind==='unit'?clause.replace(/(?:它|该设备|其)(?=的?(?:出口|入口))/,relativeTo.id):clause;
      const where=resolveStream(located+' '+bind,ctx.model,a.stream);
      if(where.question){question(where.question);if(bind)i++;continue;}
      const stream=where.stream;
      if(rows.some(x=>x.op==='bind'&&x.stream===stream.id&&x.target===type)){
        question(ask('clause','本次已在这条管线上增加同类阀门，请核对是否重复。'));continue;
      }
      let location=ctx.layout && valvePlacement(ctx.layout,stream.id,type,reserved);
      // Only the measured trial can reposition the stream's own automatic
      // caption. Keep pinned captions, badges, other labels and lines fixed.
      if(!location && ctx.layout && ctx.manualLabels &&
         !Object.hasOwn(ctx.manualLabels,'stream:'+stream.id) && !Object.hasOwn(ctx.manualLabels,stream.id)){
        const labels=ctx.layout.labels.filter(l=>l.edge_owner!=='stream:'+stream.id);
        if(labels.length!==ctx.layout.labels.length)
          location=valvePlacement({...ctx.layout,labels},stream.id,type,reserved);
      }
      if(!location){
        const prompt=ctx.layout ? '这条管线没有足够空间同时放下阀门和名称。请展开管线的直线段后重新预览。' :
          '请打开编辑总图，显示工艺管线和设备后重新检查阀位。';
        question({field:'placement',prompt,options:[{value:'retry',label:'重新检查阀位'}]});
        if(bind)i++;
        continue;
      }
      const distance=location.distance;
      reserved.push(...location.boxes);
      rows.push({op:'valve',key:i,title:'新增阀门',target:type,before:'',after:type+'（待审核）',valveType:type});
      const endpoint=ref=>{
        if(ref?.junction_id)return '连接点 '+ref.junction_id+'/'+ref.port_id;
        const u=ctx.model.units.find(x=>x.id===ref?.unit_id);
        return u ? (u.tag||u.name) : '图外边界';
      };
      rows.push({op:'bind',connection:endpoint(stream.from)+' → '+endpoint(stream.to),key:i,title:'绑定管线',target:type,stream:stream.id,distance,before:'',after:caption(stream),from:stream.from?.unit_id||stream.from?.junction_id,to:stream.to?.unit_id||stream.to?.junction_id});
      if(bind)i++;
    }else{question(ask('clause',kind==='bind'?'要绑定哪个新阀门？请写明阀门和目标管线。':'这部分希望修改什么？请补充对象和具体动作。'));}
  }
  const constraint=clauses.findIndex((t,i)=>!ctx.excluded?.includes(i)&&instruments.preserve(t));
  if(constraint>=0&&rows.some(r=>['withdraw_signal','reconnect','update_control','delete'].includes(r.op))){
    return {rows:[],questions:[{...ask('clause','保留要求与修改冲突，请明确要保留的对象。'),index:constraint,clause:clauses[constraint]}]};
  }
  return {rows,questions};
}
function explicitIndicator(text){
  const codes=instruments.codeOf(text);
  return localKind(text)==='instrument'&&codes.length>0&&codes.every(c=>c==='TI'||c==='PI');
}
module.exports={explicitIndicator,handles,relativePlacement,splitInstructions,localKind,makePlan,newName,nameValue,valvePlacement};
