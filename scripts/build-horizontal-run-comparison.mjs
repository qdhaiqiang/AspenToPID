// Place the previously verified run comparison on a separate horizontal draft.
// No values are assigned to the batch process model.
import {createHash} from 'node:crypto';
import {readFile,writeFile} from 'node:fs/promises';
import assert from 'node:assert/strict';
const [drawing,comparison,output]=process.argv.slice(2);
if(!drawing||!comparison||!output||[drawing,comparison].includes(output))throw Error('用法：node scripts/build-horizontal-run-comparison.mjs 横向图册 模拟对照图册 输出图册');
const bytes=await Promise.all([drawing,comparison].map(p=>readFile(p)));
assert.deepEqual(bytes.map(b=>createHash('sha256').update(b).digest('hex')),[
 '451f5feea9451d8a52c28be90daef987a9de495fa06b43fcaa5191463328b532',
 '97e9b8d0d4ccb5f6d54e76322072bf8b06479c5b11e5fc82338f75421c689f5d'
],'来源已改变，须重新核对');
const [source,reference]=bytes.map(b=>JSON.parse(b)),result=structuredClone(source);
const sheet=result.book.sheets[0],snapshot=sheet.snapshot,referenceSheet=reference.book.sheets[0];
assert.equal(result.format,'aspen-drawing-book/v1');assert.equal(result.book.sheets.length,1);
assert.deepEqual(snapshot.case,referenceSheet.snapshot.case);assert.deepEqual(snapshot.annotations,[]);
const notes=referenceSheet.snapshot.annotations;assert.equal(notes.length,8);
assert.match(notes[0].text,/连续稳态模拟映射参考/);assert.match(notes[4].text,/非间歇实测/);
snapshot.annotations=notes.map((note,i)=>({...note,position:{x:500,y:55+35*i}}));
sheet.title='T-101 间歇横向参考 PFD（模拟映射对照未审草稿）';
sheet.description='参考拓扑来自 RevM 间歇流程，图中文字仅为用户提供的连续稳态模拟映射快照；非间歇实测，不随模型更新，不改写正式 CAD。图例、连接与适用性须工程审核。原始运行 SHA-256 d878a369235b60ee79b6cd39232b8a04b51e551a4a1604e580cc139e7988a8fd；映射 SHA-256 0f8321993c4c74f8c6290c8b228d63a1fe92519c2d427fefb78240044f4652af。';
const expected=structuredClone(source.book.sheets[0].snapshot);expected.annotations=snapshot.annotations;
assert.deepEqual(snapshot,expected,'只允许增加静态对照文字');
await writeFile(output,JSON.stringify(result,null,2)+'\n',{flag:'wx'});
console.log(JSON.stringify({status:'UNREVIEWED_DRAFT',output,notes:notes.length,modifiedTopology:false}));
