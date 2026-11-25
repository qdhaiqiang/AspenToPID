/* Explicit CSV overlay onto existing streams; no topology inference. */
const {requireLegacyModel} = require('./legacy-model-guard.js');
const { parseOptionalNumber } = require('./numeric-input.js');
const MAX_FILE=2*1024*1024;
function parseCsv(text) {
  if (typeof text !== 'string' || text.includes('\0')) throw new Error('CSV 内容无效');
  text=text.replace(/^\uFEFF/,''); const rows=[]; let row=[], field='', quoted=false, closed=false;
  for(let i=0;i<text.length;i++) {
    const c=text[i];
    if(quoted) { if(c==='"') {if(text[i+1]==='"'){field+='"';i++;} else {quoted=false;closed=true;}} else field+=c; continue; }
    if(closed && c!==',' && c!=='\r' && c!=='\n') throw new Error('CSV 引号后的字符无效');
    if(c==='"') { if(field.length || closed) throw new Error('CSV 引号位置无效'); quoted=true; }
    else if(c===',') {row.push(field);field='';closed=false;}
    else if(c==='\r'||c==='\n') {if(c==='\r'&&text[i+1]==='\n')i++; row.push(field); if(row.some(v=>v.trim()!=='')) rows.push(row); row=[];field='';closed=false;}
    else field+=c;
  }
  if(quoted) throw new Error('CSV 存在未闭合引号');
  if(field.length||row.length||closed) {row.push(field); if(row.some(v=>v.trim()!==''))rows.push(row);}
  if(rows.length<2) throw new Error('CSV 需要表头和至少一行物流数据');
  if(rows.length>301) throw new Error('CSV 最多 300 行数据');
  if(rows.some(r=>r.length!==rows[0].length)) throw new Error('CSV 各行列数不一致');
  return rows;
}
const definitions = {
  temperature_K: ['temperature_k', x=>x], temperature_C:['temperature_k',x=>x+273.15],
  pressure_Pa_abs:['pressure_pa_abs',x=>x], pressure_kPa_abs:['pressure_pa_abs',x=>x*1000], pressure_bar_abs:['pressure_pa_abs',x=>x*100000],
  mass_flow_kg_h:['mass_flow_kg_h',x=>x], mass_flow_kg_s:['mass_flow_kg_h',x=>x*3600], mass_flow_t_h:['mass_flow_kg_h',x=>x*1000]
};
const numeric = (v,label) => {
  if(!/^[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?$/.test(v)) throw new Error(`${label} 必须是有限数字、待定或空白`);
  const n=parseOptionalNumber(v);
  if(n===null || !Number.isFinite(n))
    throw new Error(`${label} 数值溢出、非零下溢或超出安全整数范围`);
  return n;
};
function prepareCsv(text, model, digest) {
  if(!/^[a-f0-9]{64}$/.test(digest)) throw new Error('源文件 SHA-256 无效');
  if(!model || !Array.isArray(model.streams)||!Array.isArray(model.components)) throw new Error('请先加载工艺模型');
  requireLegacyModel(model);
  const rows=parseCsv(text), headers=rows[0].map(s=>s.trim()), ids=model.components.map(c=>c.id);
  if(new Set(headers).size!==headers.length || headers.filter(h=>h==='stream_id').length!==1) throw new Error('表头必须唯一且包含 stream_id');
  const fractionCols=headers.filter(h=>h.startsWith('mass_fraction:'));
  for(const h of headers) if(h!=='stream_id' && !definitions[h] && !(h.startsWith('mass_fraction:') && ids.includes(h.slice(14)))) throw new Error(`不支持的列：${h}`);
  const targets=headers.filter(h=>definitions[h]).map(h=>definitions[h][0]);
  if(new Set(targets).size!==targets.length) throw new Error('同一工况不能同时提供多个单位列');
  if(headers.length===1) throw new Error('请至少提供一个工况或组成列');
  const streamMap=new Map(model.streams.map(s=>[s.id,s])); const used=new Set(), operations=[];
  for(let index=1;index<rows.length;index++) {
    const row=Object.fromEntries(headers.map((h,i)=>[h,rows[index][i].trim()])); const id=row.stream_id;
    if(!streamMap.has(id)) throw new Error(`第 ${index+1} 行：物流 ID 不存在：${id}`);
    if(used.has(id)) throw new Error(`第 ${index+1} 行：物流 ID 重复：${id}`);used.add(id);
    const stream=streamMap.get(id), fields={};
    for(const h of headers.filter(h=>definitions[h])) {
      const raw=row[h];if(!raw)continue;const [key,convert]=definitions[h];
      const value=raw==='待定'||raw==='?' ? null : convert(numeric(raw,`${id}/${h}`));
      if(value!==null && (!Number.isFinite(value) || (key==='temperature_k' && (value<0.000001||value>1e12)) || (key==='pressure_pa_abs' && (value<0.000001||value>1e15)) || (key==='mass_flow_kg_h' && (value<0||value>1e15)))) throw new Error(`${id}/${h} 超出允许范围`);
      if(value!==stream[key]) fields[key]={before:stream[key]??null,after:value,column:h,raw};
    }
    const provided=fractionCols.filter(h=>row[h]!=='');
    if(provided.length) {
      if(!ids.length || fractionCols.length!==ids.length || provided.length!==ids.length) throw new Error(`${id}: 组成更新必须明确填写全部已登记组分`);
      const unknown=provided.filter(h=>row[h]==='待定'||row[h]==='?'); let value;
      if(unknown.length===ids.length) value=null;
      else if(unknown.length) throw new Error(`${id}: 组成不能混合数值与待定`);
      else { value=Object.fromEntries(ids.map(k=>[k,numeric(row[`mass_fraction:${k}`],`${id}/${k}`)]));
        if(Object.values(value).some(v=>v<0||v>1)||Math.abs(Object.values(value).reduce((a,b)=>a+b,0)-1)>1e-8)throw new Error(`${id}: 质量分数须在 0–1 且合计为 1`); }
      if(JSON.stringify(value)!==JSON.stringify(stream.mass_fractions??null)) fields.mass_fractions={before:stream.mass_fractions??null,after:value,column:'mass_fraction:*',raw:'完整组成'};
    }
    if(Object.keys(fields).length) operations.push({id,row:index+1,fields});
  }
  if(!operations.length) throw new Error('CSV 没有可应用的数值变化');
  return {digest,operations};
}
function applyCsv(model, plan) {
  requireLegacyModel(model);
  const candidate=structuredClone(model); const byId=new Map(candidate.streams.map(s=>[s.id,s]));
  for(const op of plan.operations) {
    const s=byId.get(op.id); if(!s) throw new Error('物流已变化，请重新导入');
    s.field_provenance ||= {};
    for(const [field,change] of Object.entries(op.fields)) {
      if(JSON.stringify(s[field]??null)!==JSON.stringify(change.before)) throw new Error('工艺数据已变化，请重新导入');
      const previous=s.field_provenance[field]||{};
      const entry={origin:change.after==null?'unknown':'imported',source_reference:`sha256:${plan.digest} / CSV 第 ${op.row} 行 / ${change.column}`,
        original_json:previous.original_json ?? JSON.stringify(Object.hasOwn(previous,'original_value') ? previous.original_value : change.before),original_origin:previous.original_origin ?? previous.origin ?? 'unknown'};
      if(entry.original_json.length>2000) throw new Error(`${op.id}: 原始值过长，无法完整记录来源`);
      const source=Object.hasOwn(previous,'original_origin') ? previous.original_source_reference : previous.source_reference; if(source) entry.original_source_reference=source;
      s[field]=change.after; s.field_provenance[field]=entry;
    }
  }
  candidate.schema_version='0.2.0'; candidate.provenance.review_status='unreviewed';
  return candidate;
}
async function readCsv(file, model) {
  if(!file || file.size>MAX_FILE) throw new Error('CSV 文件不能超过 2 MB');
  const bytes=await file.arrayBuffer();
  if(bytes.byteLength>MAX_FILE) throw new Error('CSV 文件不能超过 2 MB');
  if(!globalThis.crypto?.subtle) throw new Error('浏览器无法计算源文件 SHA-256');
  const hash=await globalThis.crypto.subtle.digest('SHA-256',bytes);
  const digest=[...new Uint8Array(hash)].map(v=>v.toString(16).padStart(2,'0')).join('');
  return prepareCsv(new TextDecoder('utf-8',{fatal:true}).decode(bytes),model,digest);
}
module.exports={parseCsv,prepareCsv,applyCsv,readCsv};
