// Add audited source-value references as static notes; no equipment design fields are changed.
import {createHash} from 'node:crypto';
import {readFile,writeFile} from 'node:fs/promises';
import assert from 'node:assert/strict';
const [drawingPath,runPath,overlayPath,output]=process.argv.slice(2);
if(!drawingPath||!runPath||!overlayPath||!output||[drawingPath,runPath,overlayPath].includes(output))
 throw Error('用法：node scripts/build-reference-equipment-comparison.mjs 对照图册 原始运行JSON 运行映射 输出图册');
const sources=await Promise.all([drawingPath,runPath,overlayPath].map(path=>readFile(path)));
const hashes=sources.map(bytes=>createHash('sha256').update(bytes).digest('hex'));
assert.deepEqual(hashes,[
 '32f36dd71e61c8d920de408ba71dc20225ef837a9b575b2deeb8b43bfaa0bdc0',
 'd878a369235b60ee79b6cd39232b8a04b51e551a4a1604e580cc139e7988a8fd',
 '0f8321993c4c74f8c6290c8b228d63a1fe92519c2d427fefb78240044f4652af'
],'输入来源已变化，必须重新核对');
const [original,run,overlay]=sources.map(bytes=>JSON.parse(bytes)),result=structuredClone(original),sheet=result.book?.sheets?.[0],snapshot=sheet?.snapshot;
if(result.format!=='aspen-drawing-book/v1'||result.book.sheets.length!==1||snapshot?.annotations?.length!==5||
   overlay.schema!=='T101-PFD-RUN-OVERLAY-1.0'||overlay.run_id!=='run-20261015-175847-216-21'||run.status!=='ASPEN_RUN_COMPLETED')
 throw Error('输入图册或运行来源不符合本次核对范围');
const tower=overlay.equipment?.['T-101'],condenser=overlay.equipment?.['E-102'],reboiler=overlay.equipment?.['E-101'];
if(!tower||!condenser||!reboiler||tower.top_temperature_c!==run.top_temp_c||tower.bottom_temperature_c!==run.bottom_temp_c||
   tower.top_pressure_pa_abs!==run.requested_input?.top_pressure_pa||tower.actual_reflux_ratio!==run.actual_reflux_ratio||
   tower.theoretical_stages!==run.requested_input?.theoretical_stages||condenser.condenser_duty_kw_abs!==Math.abs(run.condenser_duty_kw)||
   reboiler.reboiler_duty_kw_abs!==Math.abs(run.reboiler_duty_kw)||
   !['T-101','E-102','E-101'].every(id=>snapshot.case.units.some(unit=>unit.id===id)))
 throw Error('设备模拟映射与原始运行或参考设备不一致');
const notes=[
 `T-101：塔顶 ${tower.top_temperature_c} °C · ${tower.top_pressure_pa_abs} Pa(a)`,
 `E-102：冷凝负荷绝对值 ${condenser.condenser_duty_kw_abs} kW`,
 `E-101：再沸负荷绝对值 ${reboiler.reboiler_duty_kw_abs} kW`
];
snapshot.annotations.push(...notes.map((text,i)=>({id:`run-overlay-equipment-${i+1}`,kind:'text',position:{x:55,y:675+35*i},text})));
sheet.description+=' 塔及换热器数值为模拟映射参考，并非设备设计条件。';
const expected=structuredClone(original.book.sheets[0].snapshot);expected.annotations=snapshot.annotations;
assert.deepEqual(snapshot,expected,'只允许增加静态说明，不得修改工艺模型和图面');
await writeFile(output,JSON.stringify(result,null,2)+'\n',{flag:'wx'});
console.log(JSON.stringify({output,sourceHashes:hashes,notes:notes.length,modelModified:false}));
