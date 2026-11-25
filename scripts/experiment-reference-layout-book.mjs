// EXPERIMENT: make an explicitly unreviewed layout draft from the supplied RevM
// model and matching source geometry. Does not write to the server or source files.
import {readFile,writeFile,mkdtemp,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {execFileSync} from 'node:child_process';
import {createRequire} from 'node:module';
import {isDeepStrictEqual} from 'node:util';
const [snapshotPath,irPath,metadataPath,output]=process.argv.slice(2);
if(!snapshotPath||!irPath||!metadataPath||!output){console.error('用法：node scripts/experiment-reference-layout-book.mjs 版本快照.json 原始IR.json 绘图元数据.json 输出图册.json');process.exit(2)}
const require=createRequire(import.meta.url),{layoutDiagram}=require('../src/cljs/aspen_to_pid/frontend/diagram.js');
const dir=await mkdtemp(join(tmpdir(),'aspen-reference-book-'));
try{
 const input=JSON.parse(await readFile(snapshotPath,'utf8')),snapshot=structuredClone(input.snapshot||input);
 const metadata=JSON.parse(await readFile(metadataPath,'utf8')),model=snapshot.case,book=snapshot.drawing_book;
 if(!model||model.units?.length!==9||model.streams?.length!==31||book?.sheets?.length!==1||book.sheets[0].kind!=='pfd'||
    !isDeepStrictEqual(book.sheets[0].snapshot.case,model)||Object.keys(snapshot.positions||{}).length||Object.keys(snapshot.routes||{}).length||
    Object.keys(snapshot.label_offsets||{}).length||(snapshot.annotations||[]).length)
   throw Error('需要未调整过位置、路线和标注的九设备、三十一物流单页参考 PFD 快照');
 const caseFile=join(dir,'case.json');await writeFile(caseFile,JSON.stringify(model));
 execFileSync(process.execPath,['scripts/verify-reference-pfd-source.mjs',irPath,caseFile,metadataPath],{stdio:'pipe'});
 const nodes=(await layoutDiagram(model,snapshot.symbols,snapshot.mapping,{},{})).nodes,byId=new Map(nodes.map(n=>[n.id,n]));
 const scale=Number(process.env.ASPEN_REFERENCE_SCALE||.30);
 if(!Number.isFinite(scale)||scale<.2||scale>1)throw Error('布局缩放须在 0.2 至 1 之间');
 const X=x=>100+x*scale,Y=y=>100+(7500-y)*scale,positions={};
 for(const e of metadata.equipment){
   const n=byId.get('unit:'+e.tag),p=e.layout;if(!n||![p?.x,p?.y].every(Number.isFinite))throw Error(`设备位置缺失：${e.tag}`);
   let y=p.y;
   // The source tower origin is its bottom nozzle. Use the explicitly drawn
   // overhead and bottom endpoints as an approximate center, not a dimension.
   if(e.tag==='T-101'){
     const top=metadata.streams.find(s=>s.stream_id==='106')?.points?.[0],bottom=metadata.streams.find(s=>s.stream_id==='111')?.points?.[0];
     if(!top||!bottom)throw Error('塔顶或塔底参考点缺失');y=(top[1]+bottom[1])/2;
   }
   positions[n.id]={x:X(p.x)-n.width/2,y:Y(y)-n.height/2};
 }
 for(const route of metadata.streams){
   const stream=model.streams.find(s=>s.tag===route.stream_id),boundary=route.source==='BOUNDARY'?'in':route.target==='BOUNDARY'?'out':null;
   if(!stream)throw Error(`物流不匹配：${route.stream_id}`);if(!boundary)continue;
   const id=`boundary:${boundary}:${stream.id}`,n=byId.get(id),point=boundary==='in'?route.points[0]:route.points.at(-1);
   if(!n||!point?.every(Number.isFinite))throw Error(`图外位置缺失：${stream.id}`);
   positions[id]={x:X(point[0])-(boundary==='in'?n.width:0),y:Y(point[1])-n.height/2};
 }
 // Keep same-side boundary descriptions readable; this is only a layout heuristic.
 function separateBoundaries(){for(const side of ['in','out']){
   const ids=Object.keys(positions).filter(id=>id.startsWith(`boundary:${side}:`)).sort((a,b)=>positions[a].y-positions[b].y);
   for(let i=0;i<ids.length;i++)for(let j=0;j<i;j++){
     const a=ids[i],b=ids[j],n=byId.get(b);
     if(Math.abs(positions[a].x-positions[b].x)<160&&positions[a].y<positions[b].y+n.height+20)positions[a].y=positions[b].y+n.height+20;
   }
 }}
 separateBoundaries();
 // This adjacency is explicitly recorded in the user-provided metadata.
 const condenser=metadata.equipment.find(e=>e.tag==='E-102');
 if(condenser?.layout?.alignedAbove!=='T-101')throw Error('缺少冷凝器与塔的明确相邻依据');
 const link=model.streams.find(s=>s.tag==='106'),tower=byId.get('unit:T-101'),hx=byId.get('unit:E-102');
 if(link?.from?.unit_id!=='T-101'||link?.to?.unit_id!=='E-102')throw Error('塔顶连接不匹配');
 const tp=tower.data.portPositions.find(p=>p.id===`port:T-101:${link.from.port_id}`),hp=hx.data.portPositions.find(p=>p.id===`port:E-102:${link.to.port_id}`);
 if(!tp||!hp)throw Error('塔顶或冷凝器端口缺失');
 const old=positions[hx.id],next={x:positions[tower.id].x+tp.x-hp.x,y:positions[tower.id].y+tp.y-hp.y-30},dy=next.y-old.y;positions[hx.id]=next;
 for(const stream of model.streams){
   if(!stream.from&&stream.to?.unit_id==='E-102')positions[`boundary:in:${stream.id}`].y+=dy;
   if(!stream.to&&stream.from?.unit_id==='E-102')positions[`boundary:out:${stream.id}`].y+=dy;
 }
 // Moving the condenser's boundary labels can introduce new overlaps with
 // other boundaries; repeat the same non-semantic spacing after that move.
 separateBoundaries();
 const sheet=book.sheets[0];sheet.snapshot.positions=positions;
 sheet.title+='（参考布局草案）';sheet.description='依据用户提供的 RevM 布局生成的可编辑草案；图例、路线、文字与工程语义均待复核。间歇参考图不是连续 Aspen 模拟流程。';
 await writeFile(output,JSON.stringify({format:'aspen-drawing-book/v1',book},null,2)+'\n',{flag:'wx'});
 console.log(JSON.stringify({status:'DRAFT',units:model.units.length,streams:model.streams.length,positioned:Object.keys(positions).length,output,review:'required'}));
}catch(error){console.error('未生成参考布局草案：'+(error.stderr?.toString()||error.message));process.exitCode=1}
finally{await rm(dir,{recursive:true,force:true})}
