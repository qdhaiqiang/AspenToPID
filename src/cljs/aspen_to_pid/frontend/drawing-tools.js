/* Free drawing is a visual annotation, never a material stream. */
function annotationCell(annotation) {
  const points=annotation.points;
  return {id:`annotation:${annotation.id}`,source:points[0],target:points[points.length-1],
    vertices:points.slice(1,-1),data:{entityKind:'annotation',entityId:annotation.id,name:'图面线条'},
    attrs:{line:{stroke:'#806344',strokeWidth:2,strokeDasharray:'5 3',sourceMarker:null,targetMarker:null}},
    ...(annotation.note ? { labels: [{ attrs: { label: { text: annotation.note, fill: '#806344', fontSize: 12 },
      body: { fill: '#fff', fillOpacity: 0.95 } } }] } : {}), zIndex:1};
}
function textBox(annotation) {
  const width=Math.max(20,Array.from(annotation.text).reduce((n,c)=>n+(c.codePointAt(0)>0x2e80?14:8),0)+8);
  return {x:annotation.position.x,y:annotation.position.y,width,height:24};
}
function annotationTextNode(annotation) {
  const box=textBox(annotation);
  return {id:`annotation:${annotation.id}`,x:box.x,y:box.y,width:box.width,height:box.height,shape:'rect',
    attrs:{body:{fill:'transparent',stroke:'none'},label:{text:annotation.text,fill:'#263b4b',fontSize:14,refX:4,refY:'50%',textAnchor:'start',textVerticalAnchor:'middle'}},
    data:{entityKind:'annotation-text',entityId:annotation.id,position:annotation.position,name:'图面文字'},zIndex:2};
}
function renderAnnotations(graph,annotations) { for(const item of annotations || []) {
  if(item.kind==='polyline')graph.addEdge(annotationCell(item));
  else if(item.kind==='text')graph.addNode(annotationTextNode(item));
  else throw new Error('不支持的图面标注类型');
} }
function installDrawing(graph, getMode, complete, placeText) {
  let start=null, points=[], temp=null;
  const local=e=>{const p=graph.clientToLocal(e.clientX,e.clientY);return {x:Math.round(p.x*100)/100,y:Math.round(p.y*100)/100};};
  const shape=(mode,a,b,trail)=>mode==='rect'?[a,{x:b.x,y:a.y},b,{x:a.x,y:b.y},a]:mode==='pen'?[...trail,b]:[a,b];
  const begin=({e})=>{
    if(!getMode() || e.button!==0)return;
    e.preventDefault();
    if(getMode()==='text'){if(placeText)placeText(local(e));return;}
    start=local(e);points=[start];
    temp=graph.addEdge(annotationCell({id:'temporary',points:[start,start]}));
    document.addEventListener('mousemove',move);document.addEventListener('mouseup',end);
  };
  function move(e){
    if(!start)return; const current=local(e), mode=getMode();
    if(mode==='pen' && points.length<149 && Math.hypot(current.x-points.at(-1).x,current.y-points.at(-1).y)>=4)points.push(current);
    const p=shape(mode,start,current,points);temp.setSource(p[0]);temp.setTarget(p.at(-1));temp.setVertices(p.slice(1,-1));
  }
  function end(e){
    if(!start)return;const endPoint=local(e), result=shape(getMode(),start,endPoint,points);
    const distance=Math.hypot(endPoint.x-start.x,endPoint.y-start.y);
    if(temp)temp.remove();temp=null;start=null;points=[];
    document.removeEventListener('mousemove',move);document.removeEventListener('mouseup',end);
    if(distance>=3 || (getMode()==='pen' && result.length>3)) complete(result);
  }
  function cancel(e){
    const target=e.target, tag=target?.tagName?.toLowerCase();
    if(e.key!=='Escape'||!start||['input','textarea','select'].includes(tag)||target?.isContentEditable)return;
    if(temp)temp.remove();temp=null;start=null;points=[];
    document.removeEventListener('mousemove',move);document.removeEventListener('mouseup',end);
  }
  graph.on('blank:mousedown',begin);
  document.addEventListener('keydown',cancel);
  return ()=>{graph.off('blank:mousedown',begin);document.removeEventListener('mousemove',move);document.removeEventListener('mouseup',end);document.removeEventListener('keydown',cancel);if(temp)temp.remove();};
}
// Drag annotations as a single graphic; they never acquire process endpoints.
function installAnnotationDrag(graph, allowed, complete) {
  let session=null;
  const pointsOf=edge=>[edge.getSource(),...edge.getVertices(),edge.getTarget()].map(p=>({x:p.x,y:p.y}));
  const setPoints=(edge,points)=>{edge.setSource(points[0]);edge.setTarget(points.at(-1));edge.setVertices(points.slice(1,-1));};
  const point=e=>{const p=graph.clientToLocal(e.clientX,e.clientY);return {x:p.x,y:p.y};};
  const valid=points=>points.length>=2&&points.length<=150&&points.every(p=>Number.isFinite(p.x)&&Number.isFinite(p.y)&&Math.abs(p.x)<=1e6&&Math.abs(p.y)<=1e6);
  function reset(restore) {
    if (!session) return;
    if (restore && session.moved) setPoints(session.edge,session.before);
    document.removeEventListener('mousemove',move);document.removeEventListener('mouseup',end);
    session=null;
  }
  function begin({e,edge}) {
    if(session || e.button!==0 || edge.getData()?.entityKind!=='annotation' || !allowed(edge))return;
    const before=pointsOf(edge);if(!valid(before))return;
    session={edge,id:edge.getData().entityId,before,start:point(e),screen:{x:e.clientX,y:e.clientY},moved:false};
    document.addEventListener('mousemove',move);document.addEventListener('mouseup',end);
  }
  function move(e) {
    if(!session)return;
    if(!allowed(session.edge)){reset(true);return;}
    if(!session.moved && Math.hypot(e.clientX-session.screen.x,e.clientY-session.screen.y)<3)return;
    const current=point(e),dx=current.x-session.start.x,dy=current.y-session.start.y;
    const points=session.before.map(p=>({x:Math.round((p.x+dx)*100)/100,y:Math.round((p.y+dy)*100)/100}));
    if(!valid(points)){reset(true);return;}
    session.moved=true;setPoints(session.edge,points);
  }
  function end() {
    if(!session)return;
    const {edge,id,before,moved}=session, after=pointsOf(edge);
    if(moved && allowed(edge) && valid(after)) {reset(false);complete(id,before,after);}
    else reset(true);
  }
  function cancel(e) {
    const tag=e.target?.tagName?.toLowerCase();
    if(e.key==='Escape' && !['input','textarea','select'].includes(tag) && !e.target?.isContentEditable)reset(true);
  }
  graph.on('edge:mousedown',begin);document.addEventListener('keydown',cancel);
  return ()=>{reset(true);graph.off('edge:mousedown',begin);document.removeEventListener('keydown',cancel);};
}
module.exports={annotationCell,annotationTextNode,textBox,renderAnnotations,installDrawing,installAnnotationDrag};
