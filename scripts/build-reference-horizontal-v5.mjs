// Reference-only layout change: never infer process connections or conditions.
import {createHash} from 'node:crypto';
import {readFile,writeFile} from 'node:fs/promises';
import assert from 'node:assert/strict';
const [input,output]=process.argv.slice(2);
if(!input||!output||input===output)throw Error('用法：node scripts/build-reference-horizontal-v5.mjs 源图册 输出图册');
const bytes=await readFile(input);
assert.equal(createHash('sha256').update(bytes).digest('hex'),'451f5feea9451d8a52c28be90daef987a9de495fa06b43fcaa5191463328b532','横向 V4 来源已变，须重新核对');
const original=JSON.parse(bytes),result=structuredClone(original),sheet=result.book.sheets[0],snapshot=sheet.snapshot;
assert.equal(snapshot.positions['unit:E-102'].x,918);
assert.ok(Math.abs(snapshot.positions['unit:E-102'].y-400)<0.00001);
snapshot.positions['unit:E-102'].y-=30;
sheet.description+=' V5 仅上移冷凝器 30 画布单位，图例、端口、交叉及工程内容仍需审核。';
assert.deepEqual(snapshot.case,original.book.sheets[0].snapshot.case);
assert.deepEqual(snapshot.routes,original.book.sheets[0].snapshot.routes);
assert.deepEqual(snapshot.label_offsets,original.book.sheets[0].snapshot.label_offsets);
await writeFile(output,JSON.stringify(result,null,2)+'\n',{flag:'wx'});
console.log(JSON.stringify({status:'UNREVIEWED_DRAFT',output,modifiedTopology:false}));
