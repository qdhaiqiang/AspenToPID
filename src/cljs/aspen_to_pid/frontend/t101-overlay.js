/* Import an explicit T101 run-to-reference mapping; never infer connections. */
const {parseStrictJson}=require('./strict-json.js');
const {requireLegacyModel}=require('./legacy-model-guard.js');
const {marker}=require('./continuous-candidate.js');
const names={FEED:'进料',DIST:'馏出液',BOTTOM:'塔底液'};
function prepareOverlay(overlay,model,digest,material='') {
  requireLegacyModel(model);
  if(!/^[a-f0-9]{64}$/.test(digest))throw Error('映射文件摘要无效');
  if(typeof material!=='string'||material!==material.trim()||material.length>30||/[\r\n\p{Cc}]/u.test(material))throw Error('物料名称须为不超过 30 字的单行文字');
  const single=model.units?.length===1&&model.units[0].id==='T101CONT'&&model.streams?.length===3;
  const expanded=model.provenance?.notes?.includes(marker)&&model.units?.some(u=>u.id==='T101CONT')&&
    Object.keys(names).every(id=>model.streams?.filter(s=>s.id===id).length===1);
  if(overlay?.schema!=='T101-PFD-RUN-OVERLAY-1.0'||(!single&&!expanded))
    throw Error('仅支持 T101CONT 单块或其连续候选及对应的运行映射');
  const entries=Object.entries(overlay.stream_mapping||{});
  if(entries.length!==3||new Set(entries.map(([,entry])=>entry?.aspen_stream)).size!==3||
     new Set(entries.map(([tag])=>tag.toUpperCase())).size!==3)throw Error('映射必须唯一对应三条物流');
  const tags=new Set(entries.map(([tag])=>tag.toUpperCase()));
  if(model.streams.some(s=>!Object.hasOwn(names,s.id)&&s.tag&&tags.has(s.tag.trim().toUpperCase())))
    throw Error('参考物流号与其他物流位号重复');
  const operations=entries.map(([tag,entry])=>{
    const stream=model.streams.find(s=>s.id===entry?.aspen_stream),value=entry?.values;
    if(!stream||!names[stream.id]||!/^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$/.test(tag)||!value||
       typeof value.temperature_c!=='number'||!Number.isFinite(value.temperature_c)||
       stream.mass_flow_kg_h!==value.mass_flow_kg_h||stream.temperature_k!==value.temperature_c+273.15||
       stream.pressure_pa_abs!==value.pressure_pa||!value.components||Array.isArray(value.components)||
       Object.keys(value.components).length!==Object.keys(stream.mass_fractions||{}).length||
       !Object.entries(value.components).every(([key,component])=>component&&stream.mass_fractions[key]===component.mass_fraction))
      throw Error(`物流 ${entry?.aspen_stream||tag} 的工况或组成与当前模型不一致`);
    return {id:stream.id,before_tag:stream.tag??null,after_tag:tag,before_name:stream.name,
      after_name:material?`含${material}${names[stream.id]}`:stream.name};
  });
  if(!operations.some(op=>op.before_tag!==op.after_tag||op.before_name!==op.after_name))throw Error('映射没有需要应用的变更');
  return {digest,material,overlay,operations};
}
function applyOverlay(model,plan) {
  const checked=prepareOverlay(plan.overlay,model,plan.digest,plan.material);
  if(JSON.stringify(checked.operations)!==JSON.stringify(plan.operations))throw Error('工艺数据或预览已变化，请重新导入');
  const candidate=structuredClone(model);
  for(const op of checked.operations) {
    const stream=candidate.streams.find(s=>s.id===op.id);stream.field_provenance ||= {};
    for(const [field,before,after,origin,source] of [
      ['tag',op.before_tag,op.after_tag,'imported',`sha256:${plan.digest} / stream_mapping/${op.after_tag}/aspen_stream`],
      ['name',op.before_name,op.after_name,'manual',`用户输入物料名称；参考映射 sha256:${plan.digest}，待工程审核`]]) {
      if(before===after)continue;
      const previous=stream.field_provenance[field]||{};
      const entry={origin,source_reference:source,original_json:previous.original_json ?? JSON.stringify(Object.hasOwn(previous,'original_value')?previous.original_value:before),
        original_origin:previous.original_origin ?? previous.origin ?? 'unknown'};
      const originalSource=Object.hasOwn(previous,'original_origin')?previous.original_source_reference:previous.source_reference;
      if(originalSource)entry.original_source_reference=originalSource;
      stream[field]=after;stream.field_provenance[field]=entry;
    }
  }
  candidate.schema_version='0.2.0';candidate.provenance.review_status='unreviewed';
  return candidate;
}
async function readOverlay(file,model,material='') {
  if(!file||file.size>2*1024*1024)throw Error('映射 JSON 文件不能超过 2 MB');
  const bytes=await file.arrayBuffer();if(bytes.byteLength>2*1024*1024)throw Error('映射 JSON 文件不能超过 2 MB');
  if(!globalThis.crypto?.subtle)throw Error('浏览器无法计算源文件 SHA-256');
  const hash=await globalThis.crypto.subtle.digest('SHA-256',bytes),digest=[...new Uint8Array(hash)].map(v=>v.toString(16).padStart(2,'0')).join('');
  const overlay=parseStrictJson(new TextDecoder('utf-8',{fatal:true}).decode(bytes));
  return prepareOverlay(overlay,model,digest,material.trim());
}
module.exports={prepareOverlay,applyOverlay,readOverlay};
