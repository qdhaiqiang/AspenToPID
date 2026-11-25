// Visual route refinement of the reviewed v1 draft, without process edits.
import {createHash} from 'node:crypto';
import {readFile,writeFile} from 'node:fs/promises';
import assert from 'node:assert/strict';
const [input,output]=process.argv.slice(2);
if(!input||!output||input===output)throw Error('用法：node scripts/build-reference-horizontal-v2.mjs 源图册 输出图册');
const bytes=await readFile(input);
assert.equal(createHash('sha256').update(bytes).digest('hex'),'6a73c31c9c422e52067801837913123949ea658dc7ca7ac1f1e23a5aa7bfe2fe','横向来源已变，须重新核对');
const original=JSON.parse(bytes),result=structuredClone(original),sheet=result.book.sheets[0],snapshot=sheet.snapshot;
snapshot.positions['boundary:out:S-116']={x:50,y:1050};
snapshot.routes['stream:S-103']=[{x:700,y:960},{x:700,y:747}];
snapshot.label_offsets['stream:S-104']={distance:0.3,offset:-55};
sheet.description+=' V2 优化排水连接符及塔进料路线，仍须核对交叉和文字。';
assert.deepEqual(snapshot.case,original.book.sheets[0].snapshot.case);
await writeFile(output,JSON.stringify(result,null,2)+'\n',{flag:'wx'});
console.log(JSON.stringify({status:'UNREVIEWED_DRAFT',output,modifiedTopology:false}));
