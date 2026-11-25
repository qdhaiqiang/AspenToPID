// Create a separate, unreviewed route-only variant of the verified reference label draft.
import {createHash} from 'node:crypto';
import {readFile,writeFile} from 'node:fs/promises';
const [source,target]=process.argv.slice(2);
if(!source||!target||source===target)throw Error('用法：node scripts/build-reference-route-layout.mjs 输入图册.json 新图册.json');
const bytes=await readFile(source),sourceSha256=createHash('sha256').update(bytes).digest('hex');
if(sourceSha256!=='4b57b6215e9350165e00bf3886c6cf1a79160b5e8b8f20b7690cac62507b5fe7')throw Error('输入不是已核对的标注候选，需重新检查线路');
const original=JSON.parse(bytes),result=structuredClone(original),sheet=result.book?.sheets?.[0],snapshot=sheet?.snapshot;
if(result.format!=='aspen-drawing-book/v1'||result.book.sheets.length!==1||!snapshot?.case)throw Error('图册格式无效');
const key='stream:S-H-101';
if(!snapshot.case.streams.some(s=>`stream:${s.id}`===key)||!Array.isArray(snapshot.routes[key]))throw Error('加热介质供给线与核对依据不一致');
snapshot.routes[key]=[{x:2072,y:2067.831},{x:2072,y:1667.831}];
sheet.title='T-101 间歇参考 PFD（线路优化候选）';
sheet.description='紧凑、标注及线路优化候选：设备、端口和物流来自用户提供的 RevM 间歇参考数据；位置、折点和标注为图面调整。该图不是连续 Aspen 模拟流程，图例、连接、文字尺寸、交叉和其他检查提示均待人工及工程审核。';
const before=original.book.sheets[0].snapshot;
if(JSON.stringify(snapshot.case)!==JSON.stringify(before.case)||JSON.stringify(snapshot.positions)!==JSON.stringify(before.positions)||JSON.stringify(snapshot.label_offsets)!==JSON.stringify(before.label_offsets)||
   JSON.stringify(Object.fromEntries(Object.entries(snapshot.routes).filter(([id])=>id!==key)))!==JSON.stringify(Object.fromEntries(Object.entries(before.routes).filter(([id])=>id!==key))))throw Error('线路调整改变了其他图面或工艺数据');
await writeFile(target,JSON.stringify(result,null,2)+'\n',{flag:'wx'});
console.log(JSON.stringify({sourceSha256,target,route:key,units:snapshot.case.units.length,streams:snapshot.case.streams.length}));
