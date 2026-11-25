// Keep the explicitly supplied topology, adjusting only two boundary positions.
import {createHash} from 'node:crypto';
import {readFile,writeFile} from 'node:fs/promises';
import assert from 'node:assert/strict';
const [input,output]=process.argv.slice(2);
if(!input||!output||input===output)throw Error('用法：node scripts/build-reference-horizontal-v4.mjs 源图册 输出图册');
const bytes=await readFile(input);
assert.equal(createHash('sha256').update(bytes).digest('hex'),'b3c482cf3f9c3abfa0dc7381108a28b30a021e54d2d87eca1cf4af3ffca8ca32','横向来源已变，须重新核对');
const original=JSON.parse(bytes),result=structuredClone(original),sheet=result.book.sheets[0],snapshot=sheet.snapshot;
snapshot.positions['boundary:in:S-127']={x:1850,y:281};
snapshot.positions['boundary:out:S-113']={x:2050,y:348};
sheet.description+=' V4 调整两处图外连接符，仍须核对交叉和文字。';
assert.deepEqual(snapshot.case,original.book.sheets[0].snapshot.case);
await writeFile(output,JSON.stringify(result,null,2)+'\n',{flag:'wx'});
console.log(JSON.stringify({status:'UNREVIEWED_DRAFT',output,modifiedTopology:false}));
