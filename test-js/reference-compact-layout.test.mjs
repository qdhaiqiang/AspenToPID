import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join,resolve} from 'node:path';
import {spawnSync} from 'node:child_process';

test('参考紧凑图保持工艺数据，拒绝改动过的输入并保护已有文件',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'aspen-reference-candidate-'));
 try{
  const source=resolve('artifacts/aspen-import/run-20261015-175847-216-21/revm-reference-layout-experimental-v4.json'),output=join(dir,'out.json');
  const run=(input,target)=>spawnSync(process.execPath,['scripts/build-reference-compact-layout.mjs',input,target],{encoding:'utf8'});
  const first=run(source,output);assert.equal(first.status,0,first.stderr);
  const bytes=await readFile(output),candidate=JSON.parse(bytes),original=JSON.parse(await readFile(source));
  assert.deepEqual(candidate.book.sheets[0].snapshot.case,original.book.sheets[0].snapshot.case);
  assert.equal(Object.keys(candidate.book.sheets[0].snapshot.positions).length,30);
  assert.equal(Object.keys(candidate.book.sheets[0].snapshot.routes).length,6);
  assert.notEqual(run(source,output).status,0);assert.deepEqual(await readFile(output),bytes);
  original.book.sheets[0].snapshot.case.streams[0].name='已改动';
  const changed=join(dir,'changed.json'),blocked=join(dir,'blocked.json');await writeFile(changed,JSON.stringify(original));
  assert.notEqual(run(changed,blocked).status,0);await assert.rejects(readFile(blocked),{code:'ENOENT'});
 }finally{await rm(dir,{recursive:true,force:true})}
});

test('参考标注变体只改图面标注且不覆盖已有文件',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'aspen-reference-label-'));
 try{
  const source=resolve('artifacts/aspen-import/run-20261015-175847-216-21/revm-reference-layout-compact-experimental-v1.json'),output=join(dir,'label.json');
  const run=()=>spawnSync(process.execPath,['scripts/build-reference-label-layout.mjs',source,output],{encoding:'utf8'});
  const first=run();assert.equal(first.status,0,first.stderr);
  const bytes=await readFile(output),candidate=JSON.parse(bytes),original=JSON.parse(await readFile(source));
  const before=original.book.sheets[0].snapshot,after=candidate.book.sheets[0].snapshot;
  assert.deepEqual(after.case,before.case);assert.deepEqual(after.positions,before.positions);assert.deepEqual(after.routes,before.routes);
  assert.deepEqual(Object.keys(after.label_offsets).sort(),['stream:S-110','stream:S-119','stream:S-128']);
  assert.notEqual(run().status,0);assert.deepEqual(await readFile(output),bytes);
 }finally{await rm(dir,{recursive:true,force:true})}
});

test('参考线路变体只改一条线路的画布折点并保护原文件',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'aspen-reference-route-'));
 try{
  const source=resolve('artifacts/aspen-import/run-20261015-175847-216-21/revm-reference-layout-label-experimental-v1.json'),output=join(dir,'route.json');
  const run=()=>spawnSync(process.execPath,['scripts/build-reference-route-layout.mjs',source,output],{encoding:'utf8'});
  const first=run();assert.equal(first.status,0,first.stderr);
  const bytes=await readFile(output),candidate=JSON.parse(bytes),original=JSON.parse(await readFile(source));
  const before=original.book.sheets[0].snapshot,after=candidate.book.sheets[0].snapshot,key='stream:S-H-101';
  assert.deepEqual(after.case,before.case);assert.deepEqual(after.positions,before.positions);assert.deepEqual(after.label_offsets,before.label_offsets);
  assert.notDeepEqual(after.routes[key],before.routes[key]);
  const omit=routes=>Object.fromEntries(Object.entries(routes).filter(([id])=>id!==key));assert.deepEqual(omit(after.routes),omit(before.routes));
  assert.notEqual(run().status,0);assert.deepEqual(await readFile(output),bytes);
 }finally{await rm(dir,{recursive:true,force:true})}
});

test('图外输入变体只移动指定输入和两个名称，拒绝覆盖和修改过的来源',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'aspen-reference-input-'));
 try{
  const source=resolve('artifacts/aspen-import/run-20261015-175847-216-21/revm-reference-layout-route-experimental-v1.json'),output=join(dir,'input.json');
  const run=(input,target)=>spawnSync(process.execPath,['scripts/build-reference-input-layout.mjs',input,target],{encoding:'utf8'});
  const first=run(source,output);assert.equal(first.status,0,first.stderr);
  const bytes=await readFile(output),candidate=JSON.parse(bytes),original=JSON.parse(await readFile(source));
  const before=original.book.sheets[0].snapshot,after=candidate.book.sheets[0].snapshot,expected=structuredClone(before);
  expected.positions['boundary:in:S-120']=after.positions['boundary:in:S-120'];
  for(const id of ['stream:S-109','stream:S-120'])expected.label_offsets[id]=after.label_offsets[id];
  assert.notDeepEqual(after.positions['boundary:in:S-120'],before.positions['boundary:in:S-120']);assert.deepEqual(after,expected);
  assert.notEqual(run(source,output).status,0);assert.deepEqual(await readFile(output),bytes);
  original.book.sheets[0].snapshot.case.streams[0].name='已改动';
  const changed=join(dir,'changed.json'),blocked=join(dir,'blocked.json');await writeFile(changed,JSON.stringify(original));
  assert.notEqual(run(changed,blocked).status,0);await assert.rejects(readFile(blocked),{code:'ENOENT'});
 }finally{await rm(dir,{recursive:true,force:true})}
});

test('参考图名称归属变体只调整指定名称并拒绝覆盖',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'aspen-reference-association-'));
 try{
  const source=resolve('artifacts/aspen-import/run-20261015-175847-216-21/revm-reference-layout-input-experimental-v1.json'),output=join(dir,'association.json');
  const run=(input,target)=>spawnSync(process.execPath,['scripts/build-reference-association-layout.mjs',input,target],{encoding:'utf8'});
  const first=run(source,output);assert.equal(first.status,0,first.stderr);
  const bytes=await readFile(output),original=JSON.parse(await readFile(source)),candidate=JSON.parse(bytes);
  const expected=structuredClone(original.book.sheets[0].snapshot),after=candidate.book.sheets[0].snapshot;
  for(const id of ['stream:S-111','stream:S-125'])expected.label_offsets[id]={distance:0.5,offset:25};
  assert.deepEqual(after,expected);assert.notEqual(run(source,output).status,0);assert.deepEqual(await readFile(output),bytes);
  original.book.sheets[0].snapshot.case.streams[0].name='已改动';
  const changed=join(dir,'changed.json'),blocked=join(dir,'blocked.json');await writeFile(changed,JSON.stringify(original));
  assert.notEqual(run(changed,blocked).status,0);await assert.rejects(readFile(blocked),{code:'ENOENT'});
 }finally{await rm(dir,{recursive:true,force:true})}
});

test('模拟对照草稿使用固定来源和映射，只添加标明未审的静态文字',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'aspen-reference-run-comparison-'));
 try{
  const base=resolve('artifacts/aspen-import/run-20261015-175847-216-21');
  const drawing=join(base,'revm-reference-layout-association-experimental-v1.json'),source=join(base,'aspen-contract-material.json'),mapping=join(base,'t101-run-overlay-source.json'),output=join(dir,'comparison.json');
  const run=(first,second,third,target)=>spawnSync(process.execPath,['scripts/build-reference-run-comparison.mjs',first,second,third,target],{encoding:'utf8'});
  const first=run(drawing,source,mapping,output);assert.equal(first.status,0,first.stderr);
  const bytes=await readFile(output),result=JSON.parse(bytes),original=JSON.parse(await readFile(drawing));
  const before=original.book.sheets[0].snapshot,after=result.book.sheets[0].snapshot,expected=structuredClone(before);
  expected.annotations=after.annotations;assert.deepEqual(after,expected);assert.equal(after.annotations.length,5);
  assert.match(after.annotations[0].text,/待工程审核/);assert.match(after.annotations[4].text,/不随模型自动更新/);
  assert.match(after.annotations[1].text,/103 \/ FEED：610 kg\/h/);assert.match(after.annotations[2].text,/88\.7333839/);assert.match(after.annotations[3].text,/61\.0000003/);
  assert.notEqual(run(drawing,source,mapping,output).status,0);assert.deepEqual(await readFile(output),bytes);
  const altered=join(dir,'altered.json'),blocked=join(dir,'blocked.json'),data=JSON.parse(await readFile(mapping));data.stream_mapping['103'].values.mass_flow_kg_h++;
  await writeFile(altered,JSON.stringify(data));assert.notEqual(run(drawing,source,altered,blocked).status,0);await assert.rejects(readFile(blocked),{code:'ENOENT'});
 }finally{await rm(dir,{recursive:true,force:true})}
});

test('设备模拟对照校验原始运行，仅增加静态说明并保护来源',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'aspen-equipment-comparison-'));
 try{
  const base=resolve('artifacts/aspen-import/run-20261015-175847-216-21');
  const drawing=join(base,'revm-reference-run-comparison-v1.json'),runFile=join(base,'t101-original-run.json'),mapping=join(base,'t101-run-overlay-source.json'),output=join(dir,'comparison.json');
  const run=(a,b,c,d)=>spawnSync(process.execPath,['scripts/build-reference-equipment-comparison.mjs',a,b,c,d],{encoding:'utf8'});
  const first=run(drawing,runFile,mapping,output);assert.equal(first.status,0,first.stderr);
  const bytes=await readFile(output),candidate=JSON.parse(bytes),original=JSON.parse(await readFile(drawing));
  const before=original.book.sheets[0].snapshot,after=candidate.book.sheets[0].snapshot,expected=structuredClone(before);expected.annotations=after.annotations;
  assert.deepEqual(after,expected);assert.equal(after.annotations.length,8);assert.deepEqual(after.annotations.slice(0,5),before.annotations);
  assert.match(after.annotations[5].text,/88\.7333839/);assert.match(after.annotations[6].text,/187\.870508/);assert.match(after.annotations[7].text,/216\.842592/);
  assert.notEqual(run(drawing,runFile,mapping,output).status,0);assert.deepEqual(await readFile(output),bytes);
  const changed=join(dir,'changed.json'),blocked=join(dir,'blocked.json'),data=JSON.parse(await readFile(runFile));data.condenser_duty_kw++;
  await writeFile(changed,JSON.stringify(data));assert.notEqual(run(drawing,changed,mapping,blocked).status,0);await assert.rejects(readFile(blocked),{code:'ENOENT'});
 }finally{await rm(dir,{recursive:true,force:true})}
});

test('横向参考草稿仅调整三个边界位置与两条绘图路线，保护来源和工艺模型',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'aspen-reference-horizontal-'));
 try {
  const source=resolve('artifacts/aspen-import/run-20261015-175847-216-21/revm-reference-horizontal-base-v1.json'),output=join(dir,'horizontal.json');
  const run=(a,b)=>spawnSync(process.execPath,['scripts/build-reference-horizontal-draft.mjs',a,b],{encoding:'utf8'});
  const first=run(source,output);assert.equal(first.status,0,first.stderr);
  const bytes=await readFile(output),before=JSON.parse(await readFile(source)).book.sheets[0].snapshot,after=JSON.parse(bytes).book.sheets[0].snapshot,expected=structuredClone(before);
  for(const id of ['boundary:out:S-113','boundary:out:S-128','boundary:out:S-121'])expected.positions[id]=after.positions[id];
  expected.routes=after.routes;assert.deepEqual(Object.keys(after.routes).sort(),['stream:S-117','stream:S-128']);assert.deepEqual(after,expected);
  assert.notEqual(run(source,output).status,0);assert.deepEqual(await readFile(output),bytes);
  const changed=join(dir,'changed.json'),blocked=join(dir,'blocked.json');await writeFile(changed,JSON.stringify({changed:true}));
  assert.notEqual(run(changed,blocked).status,0);await assert.rejects(readFile(blocked),{code:'ENOENT'});
 }finally{await rm(dir,{recursive:true,force:true})}
});

test('横向 V2 只调整一处边界、一条路线和一个名称位置',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'aspen-horizontal-v2-'));
 try {
  const source=resolve('artifacts/aspen-import/run-20261015-175847-216-21/revm-reference-horizontal-draft-v1.json'),output=join(dir,'v2.json');
  const run=(a,b)=>spawnSync(process.execPath,['scripts/build-reference-horizontal-v2.mjs',a,b],{encoding:'utf8'});
  const first=run(source,output);assert.equal(first.status,0,first.stderr);
  const bytes=await readFile(output),before=JSON.parse(await readFile(source)).book.sheets[0].snapshot,after=JSON.parse(bytes).book.sheets[0].snapshot,expected=structuredClone(before);
  expected.positions['boundary:out:S-116']={x:50,y:1050};
  expected.routes['stream:S-103']=[{x:700,y:960},{x:700,y:747}];
  expected.label_offsets['stream:S-104']={distance:0.3,offset:-55};assert.deepEqual(after,expected);
  assert.notEqual(run(source,output).status,0);assert.deepEqual(await readFile(output),bytes);
  const changed=join(dir,'changed.json'),blocked=join(dir,'blocked.json');await writeFile(changed,JSON.stringify({changed:true}));
  assert.notEqual(run(changed,blocked).status,0);await assert.rejects(readFile(blocked),{code:'ENOENT'});
 }finally{await rm(dir,{recursive:true,force:true})}
});

test('横向 V3 只调整四处边界并恢复一条自动路线',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'aspen-horizontal-v3-'));
 try {
  const source=resolve('artifacts/aspen-import/run-20261015-175847-216-21/revm-reference-horizontal-draft-v2.json'),output=join(dir,'v3.json');
  const run=(a,b)=>spawnSync(process.execPath,['scripts/build-reference-horizontal-v3.mjs',a,b],{encoding:'utf8'});
  const first=run(source,output);assert.equal(first.status,0,first.stderr);
  const bytes=await readFile(output),before=JSON.parse(await readFile(source)).book.sheets[0].snapshot,after=JSON.parse(bytes).book.sheets[0].snapshot,expected=structuredClone(before);
  for(const id of ['boundary:out:S-121','boundary:out:S-CW-102','boundary:in:S-127','boundary:out:S-128'])expected.positions[id]=after.positions[id];
  delete expected.routes['stream:S-128'];assert.deepEqual(after,expected);
  assert.notEqual(run(source,output).status,0);assert.deepEqual(await readFile(output),bytes);
  const changed=join(dir,'changed.json'),blocked=join(dir,'blocked.json');await writeFile(changed,JSON.stringify({changed:true}));
  assert.notEqual(run(changed,blocked).status,0);await assert.rejects(readFile(blocked),{code:'ENOENT'});
 }finally{await rm(dir,{recursive:true,force:true})}
});

test('横向 V4 只调整两处边界并保护其余图面与工艺数据',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'aspen-horizontal-v4-'));
 try {
  const source=resolve('artifacts/aspen-import/run-20261015-175847-216-21/revm-reference-horizontal-draft-v3.json'),output=join(dir,'v4.json');
  const run=(a,b)=>spawnSync(process.execPath,['scripts/build-reference-horizontal-v4.mjs',a,b],{encoding:'utf8'});
  const first=run(source,output);assert.equal(first.status,0,first.stderr);
  const bytes=await readFile(output),before=JSON.parse(await readFile(source)).book.sheets[0].snapshot,after=JSON.parse(bytes).book.sheets[0].snapshot,expected=structuredClone(before);
  expected.positions['boundary:in:S-127']={x:1850,y:281};expected.positions['boundary:out:S-113']={x:2050,y:348};assert.deepEqual(after,expected);
  assert.notEqual(run(source,output).status,0);assert.deepEqual(await readFile(output),bytes);
  const changed=join(dir,'changed.json'),blocked=join(dir,'blocked.json');await writeFile(changed,JSON.stringify({changed:true}));
  assert.notEqual(run(changed,blocked).status,0);await assert.rejects(readFile(blocked),{code:'ENOENT'});
 }finally{await rm(dir,{recursive:true,force:true})}
});

test('横向模拟对照只复制已核对的静态说明，不改工艺或原图',async()=>{
 const dir=await mkdtemp(join(tmpdir(),'aspen-horizontal-comparison-'));
 try {
  const base=resolve('artifacts/aspen-import/run-20261015-175847-216-21');
  const drawing=join(base,'revm-reference-horizontal-draft-v4.json'),comparison=join(base,'revm-reference-run-comparison-v2.json'),output=join(dir,'comparison.json');
  const run=(a,b,c)=>spawnSync(process.execPath,['scripts/build-horizontal-run-comparison.mjs',a,b,c],{encoding:'utf8'});
  const first=run(drawing,comparison,output);assert.equal(first.status,0,first.stderr);
  const bytes=await readFile(output),before=JSON.parse(await readFile(drawing)).book.sheets[0].snapshot,after=JSON.parse(bytes).book.sheets[0].snapshot,expected=structuredClone(before);
  const notes=JSON.parse(await readFile(comparison)).book.sheets[0].snapshot.annotations;
  expected.annotations=notes.map((note,i)=>({...note,position:{x:500,y:55+35*i}}));assert.deepEqual(after,expected);
  assert.match(after.annotations[0].text,/连续稳态/);assert.match(after.annotations[4].text,/非间歇实测/);
  assert.notEqual(run(drawing,comparison,output).status,0);assert.deepEqual(await readFile(output),bytes);
  const changed=join(dir,'changed.json'),blocked=join(dir,'blocked.json');await writeFile(changed,JSON.stringify({changed:true}));
  assert.notEqual(run(drawing,changed,blocked).status,0);await assert.rejects(readFile(blocked),{code:'ENOENT'});
 }finally{await rm(dir,{recursive:true,force:true})}
});
