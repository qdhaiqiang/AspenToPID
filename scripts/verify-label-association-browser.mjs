// Uses an isolated test database; never points at a user workspace by default.
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join,resolve} from 'node:path';
import {spawn} from 'node:child_process';
import assert from 'node:assert/strict';
if(!process.env.ASPEN_TEST_URL)throw Error('请显式指定隔离测试服务 ASPEN_TEST_URL；脚本会写入测试图纸');
const dir=await mkdtemp(join(tmpdir(),'aspen-association-test-'));
try{
 const finalPath=resolve('artifacts/aspen-import/run-20261015-175847-216-21/revm-reference-layout-association-experimental-v1.json');
 const before=JSON.parse(await readFile(finalPath));
 const labels=before.book.sheets[0].snapshot.label_offsets;
 labels['stream:S-109']={distance:0.75,offset:-42};
 labels['stream:S-120']={distance:0.5,offset:42};
 const beforePath=join(dir,'before.json');await writeFile(beforePath,JSON.stringify(before));
 for(const [mode,path] of [['before',beforePath],['clear',finalPath]]){
  const child=spawn(process.execPath,['scripts/verify-reference-draft-book.mjs',path],{
   stdio:'inherit',env:{...process.env,ASPEN_REQUIRE_NO_FALLBACK:'1',ASPEN_LABEL_ASSOCIATION_TEST:mode,ASPEN_LABEL_ASSOCIATION_PAIRS:'stream:S-109|stream:S-120;stream:S-120|stream:S-109',ASPEN_SCREENSHOT:join(dir,`${mode}.png`)}
  });
  const code=await new Promise((resolve,reject)=>{child.once('error',reject);child.once('exit',resolve)});
  assert.equal(code,0,`${mode} 浏览器检查失败`);
 }
 console.log('PASS: 误归属提示、纠正后的画面和旧服务拒绝均已验证');
}finally{await rm(dir,{recursive:true,force:true})}
