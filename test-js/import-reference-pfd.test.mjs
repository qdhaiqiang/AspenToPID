import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtempSync,writeFileSync,readFileSync,existsSync,rmSync} from 'node:fs';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {spawnSync} from 'node:child_process';
const ref={metadata:{drawingType:'PFD',title:'测试间歇参考图'},equipment:[{tag:'T-1',name:'塔',type:'DistillationColumn',ports:['in','out']}],
 streams:[{id:'F1',number:'101',name:'进料',source:'BOUNDARY',destination:'T-1',destinationPort:'in'},
 {id:'F2',number:'102',name:'产品',source:'T-1',sourcePort:'out',destination:'BOUNDARY'}]};
test('显式设备及连接映射为独立参考图，拒绝重复端口、未知类型和覆盖',()=>{
 const dir=mkdtempSync(join(tmpdir(),'reference-pfd-'));
 try{const input=join(dir,'in.json'),output=join(dir,'out.json'),rejected=join(dir,'bad.json');
 const invoke=target=>spawnSync(process.execPath,['scripts/import-reference-pfd.mjs',input,target]);writeFileSync(input,JSON.stringify(ref));
 let result=invoke(output);assert.equal(result.status,0,result.stderr.toString());const model=JSON.parse(readFileSync(output,'utf8'));
 assert.equal(model.provenance.origin,'manual');assert.equal(model.simulation.run_status,'unknown');
 assert.deepEqual(model.units[0].ports,[{id:'in',direction:'in'},{id:'out',direction:'out'}]);
 assert.deepEqual(model.streams.map(s=>s.tag),['101','102']);assert.equal(model.streams[0].mass_flow_kg_h,null);
 assert.match(model.provenance.notes,/间歇/);assert.match(model.provenance.notes,/未提供绘图元数据/);assert.equal(invoke(output).status,1);
 const layout=join(dir,'layout.json'),located=join(dir,'located.json');
 const metadata={streams:[{stream_id:'101',source:'BOUNDARY',target:'T-1',points:[[0,0],[100,0]]},
   {stream_id:'102',source:'T-1',target:'BOUNDARY',points:[[100,100],[100,200]]}]};
 writeFileSync(layout,JSON.stringify(metadata));result=spawnSync(process.execPath,['scripts/import-reference-pfd.mjs',input,located,layout]);assert.equal(result.status,0,result.stderr.toString());
 const withLayout=JSON.parse(readFileSync(located,'utf8'));assert.equal(withLayout.units[0].ports[0].side,'left');assert.equal(withLayout.units[0].ports[1].side,'top');
 assert.match(withLayout.units[0].ports[0].field_provenance.side.source_reference,/sha256:/);
 const diagonal=structuredClone(metadata);diagonal.streams[0].points[1][1]=1;writeFileSync(layout,JSON.stringify(diagonal));
 assert.equal(spawnSync(process.execPath,['scripts/import-reference-pfd.mjs',input,rejected,layout]).status,1);assert.equal(existsSync(rejected),false);
 const bad=structuredClone(ref);bad.streams[1].sourcePort='in';writeFileSync(input,JSON.stringify(bad));
 result=invoke(rejected);assert.equal(result.status,1);assert.equal(existsSync(rejected),false);
 bad.streams[1].sourcePort='out';bad.equipment[0].type='Unknown';writeFileSync(input,JSON.stringify(bad));
 assert.equal(invoke(rejected).status,1);assert.equal(existsSync(rejected),false);
 }finally{rmSync(dir,{recursive:true,force:true})}
});
