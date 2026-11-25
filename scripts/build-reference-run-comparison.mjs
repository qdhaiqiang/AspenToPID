// Static, explicitly unreviewed simulation comparison; does not assign values to batch streams.
import {createHash} from 'node:crypto';
import {readFile,writeFile} from 'node:fs/promises';
import assert from 'node:assert/strict';
const [drawingPath,casePath,overlayPath,output]=process.argv.slice(2);
if(!drawingPath||!casePath||!overlayPath||!output||[drawingPath,casePath,overlayPath].includes(output))
 throw Error('用法：node scripts/build-reference-run-comparison.mjs 参考图册 契约JSON 运行映射 输出图册');
const sources=await Promise.all([drawingPath,casePath,overlayPath].map(path=>readFile(path)));
const hashes=sources.map(bytes=>createHash('sha256').update(bytes).digest('hex'));
assert.deepEqual(hashes,[
 'abd279c3e82ef67ffa9d59d4228cd0cfb45c79fd719be748ab11b51c438fbb8c',
 '18ce3f162d6429d4229e2819bbf3c5b03d72f05d93750f061700d9b1699d0634',
 '0f8321993c4c74f8c6290c8b228d63a1fe92519c2d427fefb78240044f4652af'
],'输入来源已变化，必须重新核对');
const [original,model,overlay]=sources.map(bytes=>JSON.parse(bytes)),result=structuredClone(original);
const sheet=result.book?.sheets?.[0],snapshot=sheet?.snapshot;
if(result.format!=='aspen-drawing-book/v1'||result.book.sheets.length!==1||!snapshot?.case||snapshot.annotations.length||
   overlay.schema!=='T101-PFD-RUN-OVERLAY-1.0'||overlay.run_id!=='run-20261015-175847-216-21'||model.units?.length!==1||model.units[0].id!=='T101CONT')
 throw Error('输入图册或模拟来源不符合本次核对范围');
const mapping=[['103','FEED'],['109','DIST'],['111','BOTTOM']];
if(Object.keys(overlay.stream_mapping||{}).length!==mapping.length)throw Error('运行映射不是三条明确物流');
const rows=mapping.map(([tag,id])=>{
 const entry=overlay.stream_mapping[tag],sim=model.streams.find(s=>s.id===id),target=snapshot.case.streams.filter(s=>s.tag===tag);
 const value=entry?.values;
 if(entry?.aspen_stream!==id||!sim||target.length!==1||target[0].id!==`S-${tag}`||!value||
    value.mass_flow_kg_h!==sim.mass_flow_kg_h||value.temperature_c+273.15!==sim.temperature_k||value.pressure_pa!==sim.pressure_pa_abs||
    Object.keys(value.components||{}).length!==Object.keys(sim.mass_fractions||{}).length||
    !Object.entries(value.components||{}).every(([key,component])=>sim.mass_fractions[key]===component.mass_fraction))
   throw Error(`模拟物流 ${id} 与映射或参考编号 ${tag} 不一致`);
 return `${tag} / ${id}：${value.mass_flow_kg_h} kg/h · ${value.temperature_c} °C · ${value.pressure_pa} Pa(a)`;
});
const texts=['连续稳态模拟映射参考 · 待工程审核',...rows,'非间歇实测；静态快照，不随模型自动更新'];
snapshot.annotations=texts.map((text,i)=>({id:`run-overlay-note-${i+1}`,kind:'text',position:{x:55,y:500+35*i},text}));
sheet.title='T-101 间歇参考 PFD（模拟映射对照草稿）';
sheet.description='独立未审图面：参考拓扑来自 RevM 间歇流程；图中文字仅为用户提供的连续稳态模拟映射快照，不是间歇实测工况，不随模型变化自动更新，不改写正式 CAD。适用性、图例和连接须工程审核。原始运行 SHA-256 d878a369235b60ee79b6cd39232b8a04b51e551a4a1604e580cc139e7988a8fd；映射 SHA-256 0f8321993c4c74f8c6290c8b228d63a1fe92519c2d427fefb78240044f4652af。';
const expected=structuredClone(original.book.sheets[0].snapshot);expected.annotations=snapshot.annotations;
assert.deepEqual(snapshot,expected,'只允许增加静态说明，不得修改参考工艺和图面');
await writeFile(output,JSON.stringify(result,null,2)+'\n',{flag:'wx'});
console.log(JSON.stringify({output,sourceHashes:hashes,run:overlay.run_id,comparison:mapping,modelModified:false}));
