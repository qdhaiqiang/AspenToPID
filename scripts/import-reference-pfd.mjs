// Convert a user-provided structured PFD reference to a separate editable case.
// This is NOT APW/BKP parsing or a conversion from a batch to continuous process.
import {readFile,writeFile} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import {createValidator} from './case-validation.mjs';
import strict from '../src/cljs/aspen_to_pid/frontend/strict-json.js';
const [sourcePath,outputPath,layoutPath]=process.argv.slice(2);
if(!sourcePath||!outputPath){console.error('用法：node scripts/import-reference-pfd.mjs 参考PFD-IR.json 输出.json [参考绘图元数据.json]');process.exit(2)}
try{
 const bytes=await readFile(sourcePath);if(bytes.length>2*1024*1024)throw Error('输入超过 2 MB');
 const ir=strict.parseStrictJson(new TextDecoder('utf-8',{fatal:true}).decode(bytes));
 if(ir?.metadata?.drawingType!=='PFD'||typeof ir.metadata.title!=='string'||!ir.metadata.title.includes('间歇')||!Array.isArray(ir.equipment)||!ir.equipment.length||!Array.isArray(ir.streams)||!ir.streams.length)
   throw Error('输入不是包含设备和物流的结构化 PFD 参考数据');
 const digest=createHash('sha256').update(bytes).digest('hex'),ref=`sha256:${digest}`;
 const typeMap={StorageTank:'vessel',RefluxDrum:'vessel',Pump:'pump',LiquidRingVacuumPump:'pump',DistillationColumn:'distillation-column',Reboiler:'heat-exchanger',Condenser:'heat-exchanger',Splitter:'other'};
 const layoutBytes=layoutPath ? await readFile(layoutPath) : null;
 if(layoutBytes && layoutBytes.length>2*1024*1024)throw Error('绘图元数据超过 2 MB');
 const layout=layoutBytes ? strict.parseStrictJson(new TextDecoder('utf-8',{fatal:true}).decode(layoutBytes)) : null;
 const layoutRef=layoutBytes ? `sha256:${createHash('sha256').update(layoutBytes).digest('hex')}` : null;
 if(layout && (!Array.isArray(layout.streams)||layout.streams.length!==ir.streams.length))throw Error('绘图元数据物流数量不一致');
 const routeMap=new Map();
 if(layout)for(const [i,r] of layout.streams.entries()){
   if(!r||typeof r.stream_id!=='string'||routeMap.has(r.stream_id)||!Array.isArray(r.points)||r.points.length<2 || r.points.some(p=>!Array.isArray(p)||p.length!==2||p.some(x=>typeof x!=='number'||!Number.isFinite(x))))throw Error(`绘图元数据线路 ${i} 无效`);
   routeMap.set(r.stream_id,{record:r,index:i});
 }
 const directions=new Map();
 const sideFrom=(points,atStart)=>{
   const a=atStart?points[0]:points.at(-1),b=atStart?points[1]:points.at(-2),dx=b[0]-a[0],dy=b[1]-a[1];
   if(dx===0&&dy!==0)return dy>0?'top':'bottom';
   if(dy===0&&dx!==0)return dx>0?'right':'left';
   throw Error('参考图中端口邻近线路不是明确的水平或垂直线段');
 };
 const ids=new Set(),equipment=new Map();
 ir.equipment.forEach((e,i)=>{if(!e||typeof e.tag!=='string'||ids.has(e.tag)||!Array.isArray(e.ports)||!e.ports.length||!typeMap[e.type])throw Error(`设备 ${i} 位号、类型或端口不受支持`);ids.add(e.tag);equipment.set(e.tag,e)});
 const use=new Map();
 const endpoint=(stream,side,direction,index)=>{
   const name=stream[side],port=stream[side==='source'?'sourcePort':'destinationPort'];
   if(name==='BOUNDARY'){if(port!=null)throw Error(`物流 ${index} 的边界不能指定设备端口`);return null;}
   const e=equipment.get(name);if(!e||typeof port!=='string'||!e.ports.includes(port))throw Error(`物流 ${index} 的 ${side} 引用了未知设备或端口`);
   const key=`${name}/${port}`;if(use.has(key))throw Error(`端口 ${key} 被多次占用`);use.set(key,direction);
   return {unit_id:name,port_id:port};
 };
 const streams=ir.streams.map((s,i)=>{
   const from=endpoint(s,'source','out',i),to=endpoint(s,'destination','in',i);
   if(!from&&!to)throw Error(`物流 ${i} 两端都是边界`);
   if(layout){
     const record=routeMap.get(s.number);
     if(!record||record.record.source!==s.source||record.record.target!==s.destination)throw Error(`物流 ${s.number} 与参考绘图元数据端点不一致`);
     for(const [end,atStart] of [[from,true],[to,false]])if(end)directions.set(`${end.unit_id}/${end.port_id}`,{side:sideFrom(record.record.points,atStart),source:`${layoutRef} /streams/${record.index}/points`});
   }
   const prov=(field)=>({origin:'imported',source_reference:`${ref} /streams/${i}/${field}`});
   const boundary=s.boundaryLabel;
   if (boundary && (from && to || typeof boundary.material!=='string' || typeof boundary.destination!=='string' || !['ISBL','OSBL'].includes(boundary.area)))
     throw Error(`物流 ${i} 的边界描述无效`);
   return {id:s.id,tag:s.number,name:s.name,from,to,temperature_k:null,pressure_pa_abs:null,mass_flow_kg_h:null,mass_fractions:null,
      ...(boundary ? {boundary:{side:from === null ? 'from' : 'to',material:boundary.material,location:boundary.destination,area:boundary.area}} : {}),
      field_provenance:{name:prov('name'),tag:prov('number'),from:prov('source'),to:prov('destination'),...(boundary ? {boundary:prov('boundaryLabel')} : {})}};
 });
 const units=ir.equipment.map((e,i)=>{
   const ports=e.ports.map(p=>{const direction=use.get(`${e.tag}/${p}`);if(!direction)throw Error(`${e.tag}/${p} 在参考连接中未明确方向`);const hint=directions.get(`${e.tag}/${p}`);return {id:p,direction,...(hint?{side:hint.side,field_provenance:{side:{origin:'imported',source_reference:hint.source}}}:{})}});
   const prov=(field)=>({origin:'imported',source_reference:`${ref} /equipment/${i}/${field}`});
   return {id:e.tag,tag:e.tag,name:e.name,type:typeMap[e.type],ports,field_provenance:{name:prov('name'),tag:prov('tag'),type:{origin:'assumption',source_reference:`${ref} /equipment/${i}/type ${e.type} → ${typeMap[e.type]}；图例须复核`}}};
 });
 const knownText=(value,path)=>{if(typeof value!=='string'||!value.trim()||value.length>500)throw Error(`${path} 缺少明确文字或过长`);return value;};
 const controls=(ir.controls||[]).map((c,i)=>`${knownText(c.tag,`控制 ${i} 位号`)}：${knownText(c.purpose,`控制 ${i} 意图`)}；最终元件 ${knownText(c.finalElement,`控制 ${i} 元件`)}；关联 ${knownText(c.related,`控制 ${i} 关联`)}`).join('\n');
 const constraints=(ir.layoutConstraints||[]).map((c,i)=>`${knownText(c.id,`约束 ${i} ID`)}：${knownText(c.requirement,`约束 ${i} 内容`)}`).join('\n');
 const unresolved=(ir.openItems||[]).map((c,i)=>`${knownText(c.id,`待定项 ${i} ID`)}：${knownText(c.description,`待定项 ${i} 描述`)}`).join('\n');
 const utilities=ir.streams.filter(s=>s.type==='utility').map(s=>`${s.number}：${s.name}`).join('\n');
 const basis=Object.fromEntries(Object.entries({controls,layout_constraints:constraints,unresolved,utilities}).filter(([,v])=>v));
 if(Object.values(basis).some(v=>v.length>2000))throw Error('参考绘图依据超过 2000 字，不能截断导入');
 const model={schema_version:'0.2.0',case_id:`BATCH-PFD-REFERENCE-${digest.slice(0,16)}`,title:`参考流程（非连续模拟）${ir.metadata.title}`,
  provenance:{origin:'manual',review_status:'unreviewed',source_reference:ref,notes:`来源为用户提供的参考 PFD 结构化 IR。此图是间歇精馏流程，不能冒充连续 Aspen 模拟流程；设备图例为工作台示意，控制意图与布局要求仅保留为参考文字，不表示已接管；${layout ? '绘图元数据仅用于端口方位' : '未提供绘图元数据，端口方位待定'}；原始位置和线路尚未复刻，工况保持待定。`},
  simulation:{run_status:'unknown',property_method:null},...(Object.keys(basis).length ? {engineering_basis:basis} : {}),components:[],units,streams};
 const schema=JSON.parse(await readFile(new URL('../schema/aspen-result.schema.json',import.meta.url),'utf8'));
 const result=createValidator(schema)(model);if(!result.valid)throw Error(`映射结果不符合契约：${result.errors.join('；')}`);
 await writeFile(outputPath,JSON.stringify(model,null,2)+'\n',{flag:'wx'});
 console.log(`已转换 ${units.length} 个设备和 ${streams.length} 条物流：${outputPath}\n原始 IR sha256:${digest}\n控制意图和布局要求仅作为文字依据，原始布局未映射；仅供参考图编辑。`);
}catch(error){console.error(`未导入：${error.message}`);process.exit(1)}
