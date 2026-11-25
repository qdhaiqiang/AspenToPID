// Create a separate, unreviewed label-only variant of the verified compact reference draft.
import {createHash} from 'node:crypto';
import {readFile,writeFile} from 'node:fs/promises';
const [source,target]=process.argv.slice(2);
if(!source||!target||source===target)throw Error('用法：node scripts/build-reference-label-layout.mjs 输入图册.json 新图册.json');
const bytes=await readFile(source),sourceSha256=createHash('sha256').update(bytes).digest('hex');
if(sourceSha256!=='6504e925dbb44489eb4a0470267b120b0a4dad6c15725cce5285026c2ae0d9b1')throw Error('输入不是已核对的紧凑候选，需重新检查标注');
const original=JSON.parse(bytes),result=structuredClone(original),sheet=result.book?.sheets?.[0],snapshot=sheet?.snapshot;
if(result.format!=='aspen-drawing-book/v1'||result.book.sheets.length!==1||!snapshot?.case)throw Error('图册格式无效');
const labels={'stream:S-110':{distance:0.5,offset:-25},'stream:S-119':{distance:0.5,offset:-25},'stream:S-128':{distance:0.5,offset:-25}};
const ids=new Set(snapshot.case.streams.map(x=>`stream:${x.id}`));
if(Object.keys(labels).some(id=>!ids.has(id))||Object.keys(snapshot.label_offsets||{}).length)throw Error('物流或原有标注与核对依据不一致');
snapshot.label_offsets=labels;
sheet.title='T-101 间歇参考 PFD（标注优化候选）';
sheet.description='紧凑布局与标注优化候选：设备、端口和物流来自用户提供的 RevM 间歇参考数据；位置、折点和标注为图面调整。该图不是连续 Aspen 模拟流程，图例、连接、文字尺寸、交叉和其他检查提示均待人工及工程审核。';
if(JSON.stringify(snapshot.case)!==JSON.stringify(original.book.sheets[0].snapshot.case)||
   JSON.stringify(snapshot.routes)!==JSON.stringify(original.book.sheets[0].snapshot.routes)||
   JSON.stringify(snapshot.positions)!==JSON.stringify(original.book.sheets[0].snapshot.positions))throw Error('标注调整改变了工艺或线路数据');
await writeFile(target,JSON.stringify(result,null,2)+'\n',{flag:'wx'});
console.log(JSON.stringify({sourceSha256,target,labels:Object.keys(labels),units:snapshot.case.units.length,streams:snapshot.case.streams.length}));
