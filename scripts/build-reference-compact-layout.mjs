// Build a separate, unreviewed drawing-only candidate from the supplied RevM reference.
// Never overwrite the source; the saved coordinates and routes remain editable.
import {createHash} from 'node:crypto';
import {readFile,writeFile} from 'node:fs/promises';
import {createRequire} from 'node:module';
const require=createRequire(import.meta.url);
const {layoutDiagram}=require('../src/cljs/aspen_to_pid/frontend/diagram.js');
const source=process.argv[2],target=process.argv[3];
if(!source||!target||source===target)throw Error('用法：node scripts/build-reference-compact-layout.mjs 输入图册.json 新图册.json');
const bytes=await readFile(source),sourceSha256=createHash('sha256').update(bytes).digest('hex');
if(sourceSha256!=='455921e8c21f33539266f65c1402c6d6db3c57b75b026687c08a91f90d1b945e')throw Error('参考输入与本候选的核对版本不一致，请重新设计和验证布局');
const original=JSON.parse(bytes),result=structuredClone(original);
if(result.format!=='aspen-drawing-book/v1'||result.book?.sheets?.length!==1)throw Error('预期单页参考图册');
const sheet=result.book.sheets[0],s=sheet.snapshot,model=s?.case;
if(model?.units?.length!==9||model?.streams?.length!==31||!model.case_id?.startsWith('BATCH-PFD-REFERENCE-'))throw Error('不是预期的间歇参考数据');
const routes={
 'stream:S-107':[{x:860,y:817.831}],
 'stream:S-H-101':[{x:1772,y:1667.831}],
 'stream:S-103':[{x:1342,y:1717.831},{x:1342,y:1579.531}],
 'stream:S-H-102':[{x:1752,y:1517.831}],
 'stream:S-120':[{x:1342,y:667.831},{x:1524,y:667.831}],
 'stream:S-105':[{x:2102,y:1867.831},{x:2102,y:2107.831},{x:1792,y:2107.831},{x:1342,y:2107.831},{x:1342,y:1814.531}]
};
const ids=new Set(model.streams.map(x=>`stream:${x.id}`));
if(Object.keys(routes).some(id=>!ids.has(id)))throw Error('候选折点引用未知物流');
const drawing=await layoutDiagram(model,s.symbols,s.mapping,{}, {},{});
s.positions=Object.fromEntries(drawing.nodes.map(n=>[n.id,{x:n.x,y:n.y}]));
const layoutSignature=createHash('sha256').update(JSON.stringify(Object.keys(s.positions).sort().map(id=>[id,Number(s.positions[id].x.toFixed(3)),Number(s.positions[id].y.toFixed(3))]))).digest('hex');
if(layoutSignature!=='9143921804f64e103fa9cf4ef0cc1da690088396d69faa8466dc9b25d80cb6ab')throw Error('自动位置已变化，原人工折点不能直接复用，请重新设计和验证');
s.routes=routes;s.label_offsets={};
if(Object.keys(s.positions).length!==30)throw Error('生成节点数异常');
sheet.title='T-101 间歇参考 PFD（紧凑布局候选）';
sheet.description='紧凑布局候选：设备、端口和物流来自用户提供的 RevM 间歇参考数据；位置和折点为图面调整。该图不是连续 Aspen 模拟流程，图例、连接、文字尺寸、交叉和其他检查提示均待人工及工程审核。';
if(JSON.stringify(model)!==JSON.stringify(original.book.sheets[0].snapshot.case))throw Error('候选改变了工艺数据');
await writeFile(target,JSON.stringify(result,null,2)+'\n',{flag:'wx'});
console.log(JSON.stringify({sourceSha256,target,units:model.units.length,streams:model.streams.length,pinnedNodes:Object.keys(s.positions).length,manualRoutes:Object.keys(routes).length}));
