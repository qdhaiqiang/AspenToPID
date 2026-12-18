// Coordinates in the original X6 viewport, before zoom-to-fit. Paper uses 96 CSS px/in.
const MIN_PT = 5.5;
// Merge protected spans. A legal seam passes through a clear corridor. For
// each sheet count minimise the sum of squared deviations from equal width.
// Unlike a greedy crop this reserves usable drawing area for the final sheet.
function axis(start,end,capacity,spans) {
  if(end-start<=capacity) return [[start,end]];
  const busy=[];
  for(const [a,b] of [...spans].sort((a,b)=>a[0]-b[0])) {
    if(b-a>capacity) throw Error('单个设备或标注超出 A3 可用范围，请改用 A1 分幅或缩短标注。');
    const last=busy.at(-1);
    if(last && a<=last[1]) last[1]=Math.max(last[1],b);
    else busy.push([a,b]);
  }
  const count=Math.ceil((end-start)/capacity);
  if(count>64) throw Error('图幅过多，请分册后打印。');
  // No object straddles a cut. Include ideal cuts inside wide empty spans,
  // even for a sheet consisting exclusively of long connecting lines.
  const gaps=[];
  let edge=start;
  for(const [a,b] of [...busy,[end,end]]){
    if(a>edge) gaps.push([edge,a]);
    edge=Math.max(edge,b);
  }
  const seams=new Set([start,end]);
  for(const [a,b] of gaps){
    seams.add((a+b)/2);
    seams.add(a);seams.add(b);
    for(let i=1;i<count;i++){
      const target=start+(end-start)*i/count;
      if(a<target && target<b) seams.add(target);
    }
  }
  const points=[...seams].filter(x=>x>=start && x<=end).sort((a,b)=>a-b);
  const states=[{n:0,cost:0}];
  for(let i=1;i<points.length;i++){
    let best;
    for(let j=i-1;j>=0 && points[i]-points[j]<=capacity;j--){
      const prev=states[j];
      if(!prev || prev.n>=64)continue;
      const n=prev.n+1,cost=prev.cost+((points[i]-points[j])/capacity)**2;
      if(!best || n<best.n || (n===best.n && cost<best.cost))best={n,cost,j};
    }
    states.push(best);
  }
  if(!states.at(-1)) throw Error('设备和标注连续占满接图区，无法无重复分幅。请移动标注或使用 A1 分幅。');
  const pieces=[];
  for(let i=points.length-1;i>0;){
    const j=states[i].j;
    pieces.unshift([points[j],points[i]]);
    i=j;
  }
  return pieces;
}

function plan(bounds,objects,minFont,width,height) {
  const {x,y,width:w,height:h}=bounds;
  if(![x,y,w,h,width,height,minFont].every(Number.isFinite)||Math.min(width,height,minFont,w,h)<=0)
    throw Error('无法确定图面字号或范围。');
  const floor=MIN_PT/(minFont*.75);
  const cols=axis(x,x+w,width/floor,objects.map(b=>[b.x,b.x+b.width]));
  const rows=axis(y,y+h,height/floor,objects.map(b=>[b.y,b.y+b.height]));
  if(cols.length*rows.length>64) throw Error('图幅过多，请分册后打印。');
  const scale=Math.min(width/Math.max(...cols.map(([a,b])=>b-a)),height/Math.max(...rows.map(([a,b])=>b-a)));
  const tiles=rows.flatMap(([top,bottom],r)=>cols.map(([left,right],c)=>{
    const n=r*cols.length+c+1;
    const links=[c&&'左接 '+(n-1),c+1<cols.length&&'右接 '+(n+1),r&&'上接 '+(n-cols.length),r+1<rows.length&&'下接 '+(n+cols.length)].filter(Boolean);
    return {left,top,right,bottom,n,links,scale,minPt:minFont*.75*scale};
  }));
  if(!objects.every(b=>tiles.some(t=>contains(t,b)))) throw Error('分幅无法完整覆盖设备或文字，请检查模型。');
  return tiles;
}
function contains(t,b){
  return t.left<=b.x && t.top<=b.y && t.right>=b.x+b.width && t.bottom>=b.y+b.height;
}
function measure(view){
  const inv=view.getCTM().inverse();
  let min=Infinity;
  const objects=[];
  for(const el of view.querySelectorAll('.x6-node,text')){
    const b=el.getBBox(), matrix=inv.multiply(el.getCTM());
    if(!b.width||!b.height)continue;
    const p=[0,1,2,3].map(i=>new DOMPoint(b.x+(i%2)*b.width,b.y+(i>>1)*b.height).matrixTransform(matrix));
    const xs=p.map(q=>q.x),ys=p.map(q=>q.y);
    const x=Math.min(...xs),y=Math.min(...ys);
    objects.push({x:x-3,y:y-3,width:Math.max(...xs)-x+6,height:Math.max(...ys)-y+6});
    if(el.localName==='text'){
      for(const part of [el,...el.querySelectorAll('tspan')]){
        const size=parseFloat(getComputedStyle(part).fontSize)*Math.hypot(matrix.c,matrix.d);
        if(size>0)min=Math.min(min,size);
      }
    }
  }
  const b=view.getBBox();
  return [{x:b.x-6,y:b.y-6,width:b.width+12,height:b.height+12},objects,min];
}

function renameIds(svg,prefix) {
  const map=new Map();
  for(const el of svg.querySelectorAll('[id]')){map.set(el.id,prefix+el.id);el.id=prefix+el.id;}
  for(const el of svg.querySelectorAll('*')) for(const a of el.attributes){
    if(!a.value.includes('#'))continue;
    const val=a.localName==='href'&&map.has(a.value.slice(1))?'#'+map.get(a.value.slice(1)):
      a.value.replace(/url\(#([^)]+)\)/g,(s,id)=>map.has(id)?'url(#'+map.get(id)+')':s);
    if(val!==a.value)a.value=val;
  }
}
// Use the settled X6 routes. A wire is listed only when it crosses a
// shared seam, never simply because it touches another line on the page.
function pageIndex(graph,tile,tiles) {
  const units=[],crossings=[];
  const {left,right,top,bottom}=tile;
  for(const node of graph.getNodes()){
    const d=node.getData();
    if(d?.entityKind!=='unit')continue;
    const b=node.getBBox(),x=b.x+b.width/2,y=b.y+b.height/2;
    if(x>=left&&x<right&&y>=top&&y<bottom)
      units.push({y,label:[d.tag||d.entityId,d.name].filter(Boolean).join('　')});
  }
  const kinds={stream:'物流','pid-signal':'信号','pid-utility-pipe':'公用工程'};
  const neighbors=tiles.filter(p=>p!==tile&&(
    (p.top===top&&(p.right===left||p.left===right))||
    (p.left===left&&(p.bottom===top||p.top===bottom))));
  for(const edge of graph.getEdges()){
    const d=edge.getData(),kind=kinds[d?.entityKind];
    if(!kind)continue;
    const view=graph.findViewByCell(edge);
    const points=[view?.sourcePoint,...(view?.routePoints||[]),view?.targetPoint];
    if(!points.every(p=>p&&Number.isFinite(p.x)&&Number.isFinite(p.y)))continue;
    const signal=edge.getLabels?.()[0]?.attrs?.label?.text;
    const label=kind+'　'+(d.entityKind==='pid-signal'&&signal?signal:[d.tag||d.entityId,d.name].filter(Boolean).join('  '));
    for(const p of neighbors){
      const horizontal=p.top===top;
      const dir=horizontal?(p.left<left?'左':'右'):(p.top<top?'上':'下');
      const axis=horizontal?'x':'y',other=horizontal?'y':'x';
      const cut=horizontal?Math.max(left,p.left):Math.max(top,p.top);
      for(let i=1;i<points.length;i++){
        const a=points[i-1],b=points[i];
        if((a[axis]<cut)===(b[axis]<cut))continue;
        const at=a[other]+(b[other]-a[other])*(cut-a[axis])/(b[axis]-a[axis]);
        if(horizontal?(at>=top&&at<bottom):(at>=left&&at<right))
          crossings.push({page:p.n,at,dir,label,id:edge.id});
      }
    }
  }
  crossings.sort((a,b)=>a.page-b.page||a.at-b.at);
  units.sort((a,b)=>a.y-b.y);
  return {units,crossings};
}
function guide(doc,graph,t,tiles,space,height){
  if(!graph||tiles.length<2||space<315)return null;
  const {units,crossings}=pageIndex(graph,t,tiles);
  if(!units.length&&!crossings.length)return null;
  const box=doc.createElement('aside');
  box.className='tile-guide';
  box.style.width=Math.min(space-36,472)+'px';
  const add=(tag,text)=>{const el=doc.createElement(tag);el.textContent=text;box.appendChild(el);};
  add('h3','接图索引　·　第 '+t.n+' 幅');
  add('small','左右边按从上到下、上下边按从左到右排列');
  const budget=Math.max(2,Math.floor((height-208)/32));
  const count=Math.min(crossings.length,budget);
  if(count){
    add('h4','跨幅物流与信号　'+crossings.length+' 处');
    for(const x of crossings.slice(0,count))add('p',x.dir+'接 '+x.page+'　'+x.label);
  }
  if(units.length&&count<budget){
    add('h4','本幅设备　'+units.length+' 台');
    for(const x of units.slice(0,budget-count))add('p',x.label);
  }
  add('small',(units.length+crossings.length>budget?'仅列部分条目。':'')+'按位号与原图逐线核对，索引不含仪表引线。');
  return box;
}

function buildSheets(sheet,source,graph,page,model){
  const width=graph.clientWidth-32,height=graph.clientHeight-56;
  const viewport=source.querySelector('.x6-graph-svg-viewport');
  const tiles=plan(...measure(viewport),width,height);
  return tiles.map(t=>{
    const copy=sheet.cloneNode(true);
    const host=copy.querySelector('.book-graph');
    const svg=host.querySelector('svg.x6-graph-svg');
    const view=svg.querySelector('.x6-graph-svg-viewport');
    view.removeAttribute('transform');
    svg.classList.remove('x6-graph-svg');
    svg.setAttribute('viewBox',[t.left,t.top,t.right-t.left,t.bottom-t.top].join(' '));
    const w=(t.right-t.left)*t.scale,h=(t.bottom-t.top)*t.scale;
    svg.style.cssText='display:block;position:static;overflow:hidden;width:'+w+'px;height:'+h+'px;max-width:none;flex:none';
    renameIds(svg,'proof-'+page+'-'+t.n+'-');
    const caption=sheet.ownerDocument.createElement('div');
    caption.className='tile-caption';
    caption.textContent='模型页 '+page+'　/　分幅 '+t.n+' / '+tiles.length+'　'+t.links.join('　')+
      (tiles.length>1?'　·　按相邻图幅接读，图形不重复':'')+'　·　图面最小字号约 '+t.minPt.toFixed(1)+' pt';
    const index=guide(sheet.ownerDocument,model,t,tiles,width-w,height);
    host.replaceChildren(svg,...(index?[index]:[]),caption);
    host.classList.add('tile-host');
    copy.dataset.minPt=t.minPt.toFixed(2);
    return copy;
  });
}
module.exports={plan,buildSheets,pageIndex};
