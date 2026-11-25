// Compare one synthetic drawing and its archived input in isolated original/restored services.
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
const [original,restored,id,sourceFile] = process.argv.slice(2);
if (!original || !restored || !id || !sourceFile) throw Error('Usage: node scripts/verify-restored-drawing.mjs ORIGINAL_URL RESTORED_URL DRAWING_ID SYNTHETIC_SOURCE');
async function json(origin,path){const r=await fetch(origin+path);assert.equal(r.status,200,`${origin}${path}`);return r.json()}
assert.deepEqual(await json(restored,`/api/assets/drawing/${id}`),await json(original,`/api/assets/drawing/${id}`));
for(const n of [1,2,3])assert.deepEqual(await json(original,`/api/assets/drawing/${id}/versions/${n}`),await json(restored,`/api/assets/drawing/${id}/versions/${n}`));
const version=await json(restored,`/api/assets/drawing/${id}/versions/3`),page=version.snapshot.drawing_book.active_id,source=await readFile(sourceFile);
for(const n of [1,2,3]){const r=await fetch(`${restored}/api/drawings/${id}/versions/${n}/input-sources/${page}/file`);assert.equal(r.status,200);assert.deepEqual(Buffer.from(await r.arrayBuffer()),source)}
assert.deepEqual(await json(original,`/api/drawings/${id}/versions/3/tables`),await json(restored,`/api/drawings/${id}/versions/3/tables`));
console.log('PASS: restored service matches versions 1–3, source bytes and tables');
if (process.argv[6] === '--write-restored') {
  const r=await fetch(`${restored}/api/assets/drawing/${id}/versions`,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({expected_version:3,snapshot:version.snapshot,message:'隔离恢复写入验证'})});
  assert.equal(r.status,201,await r.clone().text());
  assert.equal((await json(restored,`/api/assets/drawing/${id}`)).version,4);
  assert.equal((await json(original,`/api/assets/drawing/${id}`)).version,3);
  const f=await fetch(`${restored}/api/drawings/${id}/versions/4/input-sources/${page}/file`);assert.equal(f.status,200);assert.deepEqual(Buffer.from(await f.arrayBuffer()),source);
  console.log('PASS: restored service writes version 4, source inherited, original stays at 3');
}
