/* Project-owned interchange, not an Aspen native file parser. */
const { parseStrictJson } = require('./strict-json.js');
function mapFlowsheet(source, digest) {
  const fail = message => { throw new Error(message); };
  const checkKeys = (value, allowed, path) => {
    if (!value || typeof value !== 'object' || Array.isArray(value)) fail(`${path} 必须是对象`);
    const extra = Object.keys(value).filter(key => !allowed.includes(key));
    if (extra.length) fail(`${path} 包含不支持的字段：${extra.join('、')}`);
  };
  if (!/^[a-f0-9]{64}$/.test(digest)) fail('源文件 SHA-256 无效');
  if (!source || source.format !== 'aspen-flowsheet-export/v1') fail('不是受支持的流程交换格式');
  checkKeys(source,['format','origin','case_id','title','simulation','components','blocks','streams'],'/');
  if (source.simulation != null) checkKeys(source.simulation,['run_status','property_method','aspen_version'],'/simulation');
  if (!['aspen-export', 'manual', 'synthetic'].includes(source.origin)) fail('必须明确声明数据来源');
  if ((source.components != null && !Array.isArray(source.components)) || !Array.isArray(source.blocks) || !source.blocks.length || !Array.isArray(source.streams) || !source.streams.length) fail('必须提供有效设备和物流；组分可留空');
  const ref = `sha256:${digest}`;
  const idPattern = /^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$/;
  const id = (value, label) => { if (typeof value !== 'string' || !idPattern.test(value)) fail(`${label} ID 不符合数据契约`); return value; };
  const name = (value, label) => { if (typeof value !== 'string' || !value.trim() || value.length > 200) fail(`${label} 名称无效`); return value; };
  const unique = (values, label) => { if (new Set(values).size !== values.length) fail(`${label} ID 重复`); };
  const components = (source.components || []).map((c,index) => {
    checkKeys(c,['id','name','cas'],`/components/${index}`);
    return {id:id(c.id,'组分'),name:name(c.name,'组分'),cas:c.cas ?? null,
      field_provenance:{name:{origin:'imported',source_reference:`${ref} /components/${index}/name`},
        cas:{origin:c.cas == null ? 'unknown' : 'imported',source_reference:`${ref} /components/${index}/cas`}}};
  });
  unique(components.map(c=>c.id),'组分');
  const componentIds = new Set(components.map(c=>c.id));
  const units = source.blocks.map((b,index) => {
    checkKeys(b,['id','name','tag','model_class','pfd_type','process_role','ports'],`/blocks/${index}`);
    id(b.id,'设备'); name(b.name,'设备');
    if (!Array.isArray(b.ports) || !b.ports.length) fail(`${b.id} 缺少已知端口`);
    const ports = b.ports.map((p,portIndex) => { checkKeys(p,['id','direction','side','offset','service','phase','process_role'],`/blocks/${index}/ports/${portIndex}`); id(p.id, `${b.id} 端口`); if (!['in','out'].includes(p.direction)) fail(`${b.id}/${p.id} 方向无效`);
      if (p.side != null && !['left','right','top','bottom'].includes(p.side)) fail(`${b.id}/${p.id} 方位无效`);
      if (p.offset != null && (typeof p.offset !== 'number' || !Number.isFinite(p.offset) || p.offset < 0.05 || p.offset > 0.95)) fail(`${b.id}/${p.id} 偏移无效`);
      if (p.service != null && !['process','utility','unknown'].includes(p.service)) fail(`${b.id}/${p.id} 介质用途无效`);
      if (p.phase != null && !['vapor','liquid','mixed','unknown'].includes(p.phase)) fail(`${b.id}/${p.id} 相态无效`);
      if (p.process_role != null) id(p.process_role, `${b.id}/${p.id} 工艺角色`);
      const provenance = {};
      for (const k of ['side','offset','service','phase','process_role']) if (p[k] != null) provenance[k]={origin:'imported',source_reference:`${ref} /blocks/${index}/ports/${portIndex}/${k}`};
      return {id:p.id,direction:p.direction,...Object.fromEntries(['side','offset','service','phase','process_role'].filter(k=>p[k] != null).map(k=>[k,p[k]])),...(Object.keys(provenance).length ? {field_provenance:provenance} : {})}; });
    unique(ports.map(p=>p.id),`${b.id} 端口`);
    // Model class alone does not establish engineering equipment or symbol.
    const type = b.pfd_type ?? 'other';
    if (typeof type !== 'string' || !idPattern.test(type)) fail(`${b.id} 设备类型 ID 无效`);
    if (b.model_class != null && (typeof b.model_class !== 'string' || b.model_class.length > 150))
      fail(`/blocks/${index}/model_class 必须是长度不超过 150 的字符串`);
    const modelClass = b.model_class ?? '未提供';
    if (b.process_role != null) id(b.process_role, `${b.id} 工艺角色`);
    return {id:b.id,name:b.name,type,ports,...(b.tag != null ? {tag:b.tag} : {}),...(b.process_role != null ? {process_role:b.process_role} : {}),field_provenance:{
      name:{origin:'imported',source_reference:`${ref} /blocks/${index}/name; Aspen 模型类别: ${modelClass}`},
      type:{origin:b.pfd_type == null ? 'unknown' : 'imported',source_reference:`${ref} /blocks/${index}/pfd_type`},
      ...(b.process_role != null ? {process_role:{origin:'imported',source_reference:`${ref} /blocks/${index}/process_role`}} : {}),
      ...(b.tag != null ? {tag:{origin:'imported',source_reference:`${ref} /blocks/${index}/tag`}} : {})
    }};
  });
  unique(units.map(u=>u.id),'设备');
  const unitMap = new Map(units.map(u=>[u.id,u]));
  const occupied = new Set();
  const endpoint = (e, direction, sid) => {
    if (!e || !['boundary','port'].includes(e.kind)) fail(`${sid}: 端点未知；须明确 boundary 或 port，不能推断边界`);
    if (e.kind === 'boundary') { if (Object.keys(e).length !== 1) fail(`${sid}: boundary 端点字段无效`); return null; }
    if (Object.keys(e).sort().join(',') !== 'kind,port_id,unit_id') fail(`${sid}: port 端点字段无效`);
    const u = unitMap.get(e.unit_id), p = u?.ports.find(p=>p.id===e.port_id);
    if (!p || p.direction !== direction) fail(`${sid}: 端口不存在或方向错误`);
    const key = `${e.unit_id}/${e.port_id}`;
    if (occupied.has(key)) fail(`${sid}: 端口 ${key} 已被占用`);
    occupied.add(key); return {unit_id:e.unit_id,port_id:e.port_id};
  };
  const convert = (quantity, units, label, optional=false) => {
    if (quantity == null && optional) return null;
    checkKeys(quantity,['value','unit'],label);
    if (!quantity || typeof quantity.value !== 'number' || !Number.isFinite(quantity.value) || !Object.hasOwn(units,quantity.unit)) fail(`${label} 缺失或单位不支持`);
    const result = units[quantity.unit](quantity.value);
    if (!Number.isFinite(result)) fail(`${label} 超出数值范围`);
    return result;
  };
  const streams = source.streams.map((s,index) => {
    checkKeys(s,['id','name','tag','from','to','temperature','pressure','mass_flow','mass_fractions'],`/streams/${index}`);
    id(s.id,'物流'); name(s.name,'物流');
    const from = endpoint(s.from,'out',s.id), to = endpoint(s.to,'in',s.id);
    if (!from && !to) fail(`${s.id}: 物流两端不能都是边界`);
    const temperature_k = convert(s.temperature, {K:x=>x,C:x=>x+273.15}, `${s.id} 温度 /streams/${index}/temperature`, true);
    const pressure_pa_abs = convert(s.pressure, {'Pa(abs)':x=>x,'kPa(abs)':x=>x*1000,'bar(abs)':x=>x*100000}, `${s.id} 绝压 /streams/${index}/pressure`, true);
    const mass_flow_kg_h = convert(s.mass_flow, {'kg/h':x=>x,'kg/s':x=>x*3600,'t/h':x=>x*1000}, `${s.id} 质量流量 /streams/${index}/mass_flow`, true);
    if ((temperature_k !== null && (temperature_k < 0.000001 || temperature_k > 1e12)) ||
        (pressure_pa_abs !== null && (pressure_pa_abs < 0.000001 || pressure_pa_abs > 1e15)) ||
        (mass_flow_kg_h !== null && (mass_flow_kg_h < 0 || mass_flow_kg_h > 1e15))) fail(`${s.id}: 工况数值超出范围`);
    const f=s.mass_fractions ?? null;
    if (f !== null && (Array.isArray(f) || typeof f !== 'object' || !Object.keys(f).length || Object.entries(f).some(([k,v])=>!componentIds.has(k)||typeof v!=='number'||!Number.isFinite(v)||v<0||v>1) || Math.abs(Object.values(f).reduce((a,b)=>a+b,0)-1)>1e-8)) fail(`${s.id}: 质量分数无效或组分不匹配`);
    if (f !== null) {
      const missing = [...componentIds].filter(component => !Object.hasOwn(f, component));
      if (missing.length) fail(`${s.id}: /streams/${index}/mass_fractions 缺少已登记组分 ${missing.join('、')}；请明确填写，或将整项组成设为待定`);
    }
    const field_provenance = {};
    for (const [target, original] of [['temperature_k','temperature'],['pressure_pa_abs','pressure'],['mass_flow_kg_h','mass_flow']]) {
      field_provenance[target] = {origin:s[original] == null ? 'unknown' : 'imported',source_reference:`${ref} /streams/${index}/${original}`};
      if (s[original] != null) field_provenance[target].original_json = JSON.stringify(s[original]);
    }
    for (const side of ['from','to']) field_provenance[side]={origin:'imported',source_reference:`${ref} /streams/${index}/${side}`};
    field_provenance.name={origin:'imported',source_reference:`${ref} /streams/${index}/name`};
    field_provenance.mass_fractions={origin:f == null ? 'unknown' : 'imported',source_reference:`${ref} /streams/${index}/mass_fractions`};
    if (s.tag != null) field_provenance.tag={origin:'imported',source_reference:`${ref} /streams/${index}/tag`};
    return {id:s.id,name:s.name,from,to,temperature_k,pressure_pa_abs,mass_flow_kg_h,mass_fractions:f,...(s.tag != null ? {tag:s.tag} : {}),field_provenance};
  });
  unique(streams.map(s=>s.id),'物流');
  if (source.origin === 'synthetic' && source.simulation?.run_status != null && source.simulation.run_status !== 'synthetic')
    fail('合成数据的运行状态与来源冲突');
  const status = source.origin === 'synthetic' ? 'synthetic' : (source.simulation?.run_status ?? 'unknown');
  if (!['synthetic','converged','warning','not-converged','unknown'].includes(status) || (source.origin !== 'synthetic' && status === 'synthetic')) fail('运行状态无效');
  return {schema_version:'0.2.0',case_id:id(source.case_id,'案例'),title:name(source.title,'案例'),
    field_provenance:{title:{origin:'imported',source_reference:`${ref} /title`}},
    provenance:{origin:source.origin,review_status:'unreviewed',source_reference:ref,notes:'由用户提供的项目结构化交换文件转换；源数据、端口、设备映射及运行状态均需工程师核实。并非 Aspen 原生 APW/BKP 解析。'},
    simulation:{run_status:status,property_method:source.simulation?.property_method ?? null,aspen_version:source.simulation?.aspen_version ?? null,
      field_provenance:{
        run_status:{origin:source.simulation?.run_status == null ? (source.origin === 'synthetic' ? 'synthetic' : 'unknown') : 'imported',
          source_reference:`${ref} /${source.simulation?.run_status == null && source.origin === 'synthetic' ? 'origin' : 'simulation/run_status'}`},
        property_method:{origin:source.simulation?.property_method == null ? 'unknown' : 'imported',source_reference:`${ref} /simulation/property_method`},
        aspen_version:{origin:source.simulation?.aspen_version == null ? 'unknown' : 'imported',source_reference:`${ref} /simulation/aspen_version`}
      }},components,units,streams};
}

async function readInputFile(file) {
  if (!file || file.size > 2*1024*1024) throw new Error('JSON 文件不能超过 2 MB');
  const bytes=await file.arrayBuffer();
  if (bytes.byteLength > 2 * 1024 * 1024) throw new Error('JSON 文件不能超过 2 MB');
  const source=parseStrictJson(new TextDecoder('utf-8',{fatal:true}).decode(bytes));
  if (source?.format !== 'aspen-flowsheet-export/v1') return source;
  if (!globalThis.crypto?.subtle) throw new Error('浏览器无法计算源文件 SHA-256');
  const hash=await globalThis.crypto.subtle.digest('SHA-256',bytes);
  const digest=[...new Uint8Array(hash)].map(v=>v.toString(16).padStart(2,'0')).join('');
  return mapFlowsheet(source,digest);
}
module.exports={mapFlowsheet,readInputFile};
