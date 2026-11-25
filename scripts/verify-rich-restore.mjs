// Compare only disposable local synthetic services prepared by prepare-backup-fixture.mjs.
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
const [original,restored,fixturePath,flag]=process.argv.slice(2);
if(flag!=='--synthetic-only'||![original,restored].every(x=>['127.0.0.1','localhost','::1'].includes(new URL(x).hostname))) throw Error('Usage: node scripts/verify-rich-restore.mjs ORIGINAL_LOCAL RESTORED_LOCAL FIXTURE_RESULT --synthetic-only');
const fixture=JSON.parse(await readFile(fixturePath,'utf8')),{drawing:id,page,draft,sha}=fixture,source=Buffer.from(fixture.source,'base64');
for(let i=0;i<80;i++){try{const r=await fetch(restored+'/api/assets/drawing');if(r.ok)break}catch{}await new Promise(r=>setTimeout(r,200));if(i===79)throw Error('restored service unavailable')}
async function json(origin,path){const r=await fetch(origin+path);assert.equal(r.status,200,`${origin}${path}`);return r.json()}
async function bytes(origin,path){const r=await fetch(origin+path);assert.equal(r.status,200,`${origin}${path}`);return Buffer.from(await r.arrayBuffer())}
for(let n=1;n<=5;n++){
 assert.deepEqual(await json(original,`/api/assets/drawing/${id}/versions/${n}`),await json(restored,`/api/assets/drawing/${id}/versions/${n}`));
 const path=`/api/drawings/${id}/versions/${n}/input-sources/${page}/file`;
 assert.deepEqual(await bytes(original,path),await bytes(restored,path));
}
for(const path of [`/api/drawings/${id}/versions/5/reimport-evidence/0`,`/api/drawings/${id}/versions/5/reimport-exclusions/0`,`/api/drawings/${id}/branch-drafts/${draft}`])
 assert.deepEqual(await json(original,path),await json(restored,path));
assert.deepEqual(await bytes(restored,`/api/drawings/${id}/versions/5/reimport-source`),source);
assert.equal((await json(restored,`/api/drawings/${id}/versions/5/reimport-evidence/0`)).source_sha256,sha);
const branch=await json(restored,`/api/drawings/${id}/branch-drafts/${draft}`);assert.ok(branch.candidate.junctions.some(x=>x.id==='backup-j'));
console.log(JSON.stringify({status:'PASS',drawing:id,versions:[1,2,3,4,5],archivedInput:'byte-identical',reimport:'source bytes, audit and exclusions match',branchDraft:'candidate and replay record match',sha}));
