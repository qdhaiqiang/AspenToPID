/* Review-only comparison of a new simulation exchange file against the current sheet. */
const {requireLegacyModel} = require('./legacy-model-guard.js');
const { parseStrictJson } = require('./strict-json.js');
const flowsheet = require('./aspen-flowsheet-import.js');
const validation = require('./validation.js');
const fields = ['temperature_k','pressure_pa_abs','mass_flow_kg_h','mass_fractions'];
const maxFile = 2 * 1024 * 1024;
const sorted = values => [...values].sort();
const normalized = value => {
  if (Array.isArray(value)) return value.map(normalized);
  if (value && typeof value === 'object') return Object.fromEntries(Object.keys(value).sort().map(k => [k,normalized(value[k])]));
  return value ?? null;
};
const equal = (a,b) => JSON.stringify(normalized(a)) === JSON.stringify(normalized(b));
const indexById = list => new Map(list.map(item => [item.id,item]));
const pathKey = (id,field) => `${id}|${field}`;

function prepare(current, incoming, digest, format='contract') {
  if (!/^[a-f0-9]{64}$/.test(digest)) throw new Error('源文件摘要无效');
  if (!current || !incoming || !Array.isArray(current.streams) || !Array.isArray(incoming.streams)) throw new Error('工艺模型无效');
  requireLegacyModel(current); requireLegacyModel(incoming);
  const structural = [], other = [], operations = [], unknown = [];
  if (current.case_id !== incoming.case_id) structural.push(`案例 ID 不一致：${current.case_id} → ${incoming.case_id}`);
  if (current.provenance?.origin !== incoming.provenance?.origin) structural.push('案例来源类型不同，不能按同一次流程匹配');
  const compareIds = (kind, a, b) => {
    const before = sorted(a.map(x=>x.id)), after = sorted(b.map(x=>x.id));
    if (!equal(before,after)) {
      const added=after.filter(x=>!before.includes(x)), removed=before.filter(x=>!after.includes(x));
      structural.push(`${kind} ID 不一致${added.length ? `；新文件新增：${added.join('、')}` : ''}${removed.length ? `；新文件缺少：${removed.join('、')}` : ''}`);
      const oldItems=indexById(a), newItems=indexById(b);
      for (const id of added) other.push({label:`新增${kind} ${id}（新文件第 ${b.findIndex(item=>item.id===id)+1} 项）`,before:null,before_missing:true,after:newItems.get(id)});
      for (const id of removed) other.push({label:`缺少${kind} ${id}（原模型第 ${a.findIndex(item=>item.id===id)+1} 项）`,before:oldItems.get(id),after:null,after_missing:true});
    }
  };
  for (const [kind,key] of [['组分','components'],['设备','units'],['物流','streams']]) compareIds(kind,current[key],incoming[key]);
  const units=indexById(incoming.units), streams=indexById(incoming.streams), components=indexById(incoming.components);
  const streamIndices=new Map(incoming.streams.map((item,index)=>[item.id,index]));
  const otherChange=(label,a,b)=>{if(!equal(a,b))other.push({label,before:a??null,after:b??null});};
  otherChange('案例名称',current.title,incoming.title);
  otherChange('工程依据说明',current.engineering_basis,incoming.engineering_basis);
  otherChange('项目绘图规则',current.drawing_rules,incoming.drawing_rules);
  for (const key of ['run_status','property_method','aspen_version']) otherChange(`模拟信息 / ${key}`,current.simulation?.[key],incoming.simulation?.[key]);
  for (const component of current.components) {const next=components.get(component.id);if(!next)continue;
    for(const key of ['name','cas'])otherChange(`组分 ${component.id} / ${key}`,component[key],next[key]);}
  for (const unit of current.units) {
    const next=units.get(unit.id);if(!next)continue;
    if(unit.type!==next.type) structural.push(`设备 ${unit.id} 的类型不同：${unit.type} → ${next.type}`);
    const oldPorts=indexById(unit.ports), newPorts=indexById(next.ports);
    for (const id of sorted([...oldPorts.keys()].filter(id=>!newPorts.has(id)))) {
      structural.push(`设备 ${unit.id} 删除端口 ${id}（原方向 ${oldPorts.get(id).direction}）`);
      other.push({label:`缺少端口 ${unit.id}/${id}（原设备第 ${unit.ports.findIndex(port=>port.id===id)+1} 项）`,before:oldPorts.get(id),after:null,after_missing:true});
    }
    for (const id of sorted([...newPorts.keys()].filter(id=>!oldPorts.has(id)))) {
      structural.push(`设备 ${unit.id} 新增端口 ${id}（方向 ${newPorts.get(id).direction}）`);
      other.push({label:`新增端口 ${unit.id}/${id}（新设备第 ${next.ports.findIndex(port=>port.id===id)+1} 项）`,before:null,before_missing:true,after:newPorts.get(id)});
    }
    for (const id of sorted([...oldPorts.keys()].filter(id=>newPorts.has(id)))) {
      const before=oldPorts.get(id).direction, after=newPorts.get(id).direction;
      if (before!==after) structural.push(`设备 ${unit.id} 端口 ${id} 方向不同：${before} → ${after}`);
    }
    for(const key of ['name','tag'])otherChange(`设备 ${unit.id} / ${key}`,unit[key],next[key]);
    otherChange(`设备 ${unit.id} / design_conditions`,unit.design_conditions,next.design_conditions);
    const ports=indexById(next.ports);
    for(const port of unit.ports) {const p=ports.get(port.id);if(p)for(const key of ['side','offset','symbol_binding'])otherChange(`端口 ${unit.id}/${port.id} / ${key}`,port[key],p[key]);}
  }
  for (const stream of current.streams) {
    const next=streams.get(stream.id);if(!next)continue;
    for(const side of ['from','to'])if(!equal(stream[side],next[side])) {
      const endpoint = value => value ? `${value.unit_id}/${value.port_id}` : '界外';
      structural.push(`物流 ${stream.id} 的${side==='from'?'来源':'去向'}连接不同：${endpoint(stream[side])} → ${endpoint(next[side])}`);
    }
    for(const key of ['name','tag'])otherChange(`物流 ${stream.id} / ${key}`,stream[key],next[key]);
    for(const field of fields) {
      const before=stream[field]??null, after=next[field]??null;
      if(equal(before,after))continue;
      if(after===null){unknown.push({id:stream.id,field,before});continue;}
      const previous=stream.field_provenance?.[field];
      const protectedValue=before!==null && (!previous || ['manual','assumption','unknown'].includes(previous.origin));
      operations.push({key:pathKey(stream.id,field),id:stream.id,field,before,after,protected:protectedValue,
        previous_origin:previous?.origin || 'unknown',selected:!protectedValue,
        source_index:streamIndices.get(stream.id),
        raw_source:format==='flowsheet' ? (next.field_provenance?.[field]?.original_json ?? null) : null});
    }
  }
  return {digest,format,structural,other,unknown,operations};
}

function apply(current, plan, chosen) {
  requireLegacyModel(current);
  if(plan.structural.length)throw new Error('拓扑或案例不一致，不能套用工况。');
  if(!Array.isArray(chosen) || new Set(chosen).size!==chosen.length)throw new Error('选择的字段无效');
  if(!chosen.length)throw new Error('请先选择要更新的字段。');
  if(chosen.length>30)throw new Error('单次最多更新 30 项字段，请分批应用以保留完整修改记录。');
  const allowed=new Map(plan.operations.map(op=>[op.key,op]));
  if(chosen.some(key=>!allowed.has(key)))throw new Error('选择的字段不在预览中。');
  const candidate=structuredClone(current), byId=indexById(candidate.streams);
  for(const key of chosen) {
    const op=allowed.get(key), stream=byId.get(op.id);
    if(!stream || !equal(stream[op.field],op.before))throw new Error('工况已变化，请重新导入。');
    if(!Number.isInteger(op.source_index) || op.source_index<0)throw new Error('源文件字段位置无效，请重新导入。');
    const previous=stream.field_provenance?.[op.field] || {};
    const original=previous.original_json ?? JSON.stringify(Object.hasOwn(previous,'original_value') ? previous.original_value : op.before);
    if(original.length>2000)throw new Error(`${op.id}: 原始值过长，无法完整记录来源。`);
    const sourceField=plan.format==='flowsheet' ? ({temperature_k:'temperature',pressure_pa_abs:'pressure',mass_flow_kg_h:'mass_flow'}[op.field] || op.field) : op.field;
    const raw=op.raw_source && op.raw_source.length<200 ? ` / 原始量:${op.raw_source}` : '';
    const provenance={origin:'imported',source_reference:`sha256:${plan.digest} /streams/${op.source_index}/${sourceField}${raw}`,
      original_json:original,original_origin:previous.original_origin ?? previous.origin ?? 'unknown'};
    const originRef=Object.hasOwn(previous,'original_origin') ? previous.original_source_reference : previous.source_reference;
    if(originRef)provenance.original_source_reference=originRef;
    stream[op.field]=structuredClone(op.after);stream.field_provenance ||= {};stream.field_provenance[op.field]=provenance;
  }
  candidate.schema_version='0.2.0';candidate.provenance.review_status='unreviewed';
  if(candidate.provenance.origin==='synthetic') {
    const check=validation.checkSyntheticBalanceDetails(candidate);
    if(check.errors.length)throw new Error(`合成案例质量不平衡：${check.errors.join('；')}。请调整选择后重试。`);
  }
  return candidate;
}

// Each page has an independent case snapshot, even if it has no P&ID candidates.
function otherPageImpacts(book, caseId, activeId, selectedIds) {
  const ids = new Set(selectedIds);
  return (book?.sheets || []).flatMap(sheet => {
    const snapshot = sheet.snapshot;
    if (sheet.id === activeId || snapshot?.case?.case_id !== caseId) return [];
    const matched = new Set((snapshot.case.streams || []).filter(stream => ids.has(stream.id)).map(stream => stream.id));
    if (!matched.size) return [];
    const candidates = (snapshot.pid?.items || []).filter(item => matched.has(item.stream_id)).length;
    return [{ id: sheet.id, title: sheet.title, stream_count: matched.size, candidate_count: candidates }];
  });
}

// Preview only; a changed page is never rewritten until a cross-page transaction exists.
function otherPageFieldImpacts(book, caseId, activeId, operations, currentModel = null) {
  return (book?.sheets || []).flatMap(sheet => {
    const model = sheet.snapshot?.case;
    if (sheet.id === activeId || model?.case_id !== caseId || !operations.length) return [];
    const streams = indexById(model.streams || []);
    const changes = operations.map(op => {
      const stream = streams.get(op.id);
      if (!stream) return {id:op.id,field:op.field,status:'missing',before:op.before,after:op.after,current:null,protected:false};
      const current = stream[op.field] ?? null;
      const origin = stream.field_provenance?.[op.field]?.origin || 'unknown';
      const status = equal(current,op.after) ? 'already-applied' : equal(current,op.before) ? 'matches-base' : 'conflict';
      return {id:op.id,field:op.field,status,before:op.before,after:op.after,current,
        protected:current !== null && ['manual','assumption','unknown'].includes(origin),origin};
    });
    // Equal field values do not establish that a page has the same engineering topology.
    let structural = [];
    if (currentModel) {
      try { structural = prepare(currentModel,model,'0'.repeat(64)).structural; }
      catch (_) { structural = ['无法比较该图页工艺结构，需人工核对']; }
    }
    return [{id:sheet.id,title:sheet.title,structural,changes}];
  });
}

// The server invalidates every decision on a changed case until dependencies are modeled explicitly.
function invalidatePageDecisions(pid) {
  if (!pid) return null;
  const next = structuredClone(pid);
  next.items = next.items.map(item => ['confirmed','rejected'].includes(item.status)
    ? {...item,status:'needs-review',reviewer:null} : item);
  return next;
}

async function readFile(file,current,schema) {
  if(!file || file.size>maxFile)throw new Error('JSON 文件不能超过 2 MB');
  const bytes=await file.arrayBuffer();
  if(bytes.byteLength>maxFile)throw new Error('JSON 文件不能超过 2 MB');
  if(!globalThis.crypto?.subtle)throw new Error('浏览器无法计算源文件 SHA-256，请通过 HTTPS 或 localhost 访问应用');
  const digest=[...new Uint8Array(await globalThis.crypto.subtle.digest('SHA-256',bytes))].map(v=>v.toString(16).padStart(2,'0')).join('');
  const raw=parseStrictJson(new TextDecoder('utf-8',{fatal:true}).decode(bytes));
  const incoming=raw?.format==='aspen-flowsheet-export/v1'?flowsheet.mapFlowsheet(raw,digest):raw;
  const check=validation.createValidator(schema)(incoming);
  if(!check.valid)throw new Error(`新文件无效：${check.errors.join('；')}`);
  return prepare(current,incoming,digest,raw?.format==='aspen-flowsheet-export/v1'?'flowsheet':'contract');
}
module.exports={prepare,apply,readFile,otherPageImpacts,otherPageFieldImpacts,invalidatePageDecisions};
