// Move only the displayed condenser in the batch reference with static run comparison.
import {createHash} from 'node:crypto';
import {readFile,writeFile} from 'node:fs/promises';
import assert from 'node:assert/strict';
const [input,output]=process.argv.slice(2);
if(!input||!output||input===output)throw Error('用法：node scripts/build-horizontal-comparison-spacing.mjs 源图册 输出图册');
const bytes=await readFile(input);
assert.equal(createHash('sha256').update(bytes).digest('hex'),'771ddb6373a40855d1e8994e4d50e15e00d90f7162af8bca5983c1027c56c499','对照图来源已变，须重新核对');
const original=JSON.parse(bytes),result=structuredClone(original),sheet=result.book.sheets[0],snapshot=sheet.snapshot;
assert.equal(snapshot.positions['unit:E-102'].x,918);assert.ok(Math.abs(snapshot.positions['unit:E-102'].y-400)<0.00001);
assert.equal(snapshot.annotations.length,8);
snapshot.positions['unit:E-102'].y-=30;
sheet.description+=' V2 仅上移 E-102 以改善间距；连续稳态模拟数据仍是静态对照，非间歇实测，适用性待审核。';
for(const key of ['case','routes','label_offsets','annotations'])assert.deepEqual(snapshot[key],original.book.sheets[0].snapshot[key]);
await writeFile(output,JSON.stringify(result,null,2)+'\n',{flag:'wx'});
console.log(JSON.stringify({status:'UNREVIEWED_STATIC_COMPARISON',output,modifiedTopology:false}));
