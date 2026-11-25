// Refine four boundary positions in an independent draft; topology is untouched.
import {createHash} from 'node:crypto';
import {readFile,writeFile} from 'node:fs/promises';
import assert from 'node:assert/strict';
const [input,output]=process.argv.slice(2);
if(!input||!output||input===output)throw Error('用法：node scripts/build-reference-horizontal-v3.mjs 源图册 输出图册');
const bytes=await readFile(input);
assert.equal(createHash('sha256').update(bytes).digest('hex'),'1c061a3538fbe85bc47ca001c7067816b513ec4ed6ac9a09ea89db4e5fbd05c1','横向来源已变，须重新核对');
const original=JSON.parse(bytes),result=structuredClone(original),sheet=result.book.sheets[0],snapshot=sheet.snapshot;
snapshot.positions['boundary:out:S-121']={x:1800,y:950};
snapshot.positions['boundary:out:S-CW-102']={x:1150,y:494};
snapshot.positions['boundary:in:S-127']={x:1850,y:200};
snapshot.positions['boundary:out:S-128']={x:2050,y:550};
delete snapshot.routes['stream:S-128'];
sheet.description+=' V3 调整四个图外连接符并恢复一条自动走线，仍须核对交叉和文字。';
assert.deepEqual(snapshot.case,original.book.sheets[0].snapshot.case);
await writeFile(output,JSON.stringify(result,null,2)+'\n',{flag:'wx'});
console.log(JSON.stringify({status:'UNREVIEWED_DRAFT',output,modifiedTopology:false}));
