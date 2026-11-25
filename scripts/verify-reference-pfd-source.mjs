// Read-only exact topology and identity comparison with the user-provided IR.
import {readFile} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import assert from 'node:assert/strict';
const [referencePath,casePath,layoutPath]=process.argv.slice(2);assert.ok(referencePath&&casePath,'需要原始 IR 和约定 JSON');
const bytes=await readFile(referencePath),ir=JSON.parse(bytes),model=JSON.parse(await readFile(casePath,'utf8'));
const digest=createHash('sha256').update(bytes).digest('hex');assert.equal(model.provenance.source_reference,`sha256:${digest}`);
assert.equal(model.units.length,ir.equipment.length);assert.equal(model.streams.length,ir.streams.length);
for(const e of ir.equipment){const unit=model.units.find(u=>u.id===e.tag);assert.ok(unit,e.tag);assert.equal(unit.tag,e.tag);assert.equal(unit.name,e.name);assert.deepEqual(unit.ports.map(p=>p.id).sort(),[...e.ports].sort());}
for(const source of ir.streams){const stream=model.streams.find(s=>s.id===source.id);assert.ok(stream,source.id);assert.equal(stream.name,source.name);assert.equal(stream.tag,source.number);
 for(const [side,ref,port] of [['from','source','sourcePort'],['to','destination','destinationPort']]){
  if(source[ref]==='BOUNDARY')assert.equal(stream[side],null);else assert.deepEqual(stream[side],{unit_id:source[ref],port_id:source[port]});
 }
 if(source.boundaryLabel)assert.deepEqual(stream.boundary,{side:source.source==='BOUNDARY'?'from':'to',material:source.boundaryLabel.material,location:source.boundaryLabel.destination,area:source.boundaryLabel.area});else assert.equal(stream.boundary,undefined);
 assert.equal(stream.temperature_k,null);assert.equal(stream.pressure_pa_abs,null);assert.equal(stream.mass_flow_kg_h,null);assert.equal(stream.mass_fractions,null);
}
if(layoutPath){
 const raw=await readFile(layoutPath),layout=JSON.parse(raw),sha=createHash('sha256').update(raw).digest('hex');
 const routes=new Map(layout.streams.map((r,i)=>[r.stream_id,{...r,index:i}]));
 const direction=(points,start)=>{const a=start?points[0]:points.at(-1),b=start?points[1]:points.at(-2),dx=b[0]-a[0],dy=b[1]-a[1];if(dx===0&&dy!==0)return dy>0?'top':'bottom';if(dy===0&&dx!==0)return dx>0?'right':'left';throw Error('端点线路非正交')};
 for(const s of ir.streams){const r=routes.get(s.number);assert.ok(r);assert.equal(r.source,s.source);assert.equal(r.target,s.destination);
  for(const [side,endpoint,atStart] of [['from',s.source,true],['to',s.destination,false]])if(endpoint!=='BOUNDARY'){
   const stream=model.streams.find(x=>x.id===s.id),ref=stream[side],port=model.units.find(u=>u.id===ref.unit_id).ports.find(p=>p.id===ref.port_id);
   assert.equal(port.side,direction(r.points,atStart));assert.equal(port.field_provenance.side.source_reference,`sha256:${sha} /streams/${r.index}/points`);
  }
 }
}
for(const c of ir.controls||[])for(const value of [c.tag,c.purpose,c.finalElement,c.related])assert.ok(model.engineering_basis.controls.includes(value));
for(const c of ir.layoutConstraints||[])assert.ok(model.engineering_basis.layout_constraints.includes(c.requirement));
for(const c of ir.openItems||[])assert.ok(model.engineering_basis.unresolved.includes(c.description));
console.log(JSON.stringify({status:'PASS',sourceSha256:digest,units:model.units.length,streams:model.streams.length,boundaryDescriptionsInModel:true,controlIntentsInBasis:true,controlLoopsInModel:false}));
