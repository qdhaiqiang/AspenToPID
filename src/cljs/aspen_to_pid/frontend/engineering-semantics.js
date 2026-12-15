/* 只修改显式提供的语义字段；工艺连接、图例和工况保持原样。 */
const fields = ['process_role','service','phase'];
const identifier = /^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$/;
const valid = (field,value) => value === '' || (field === 'service' ? ['process','utility','unknown'].includes(value) :
  field === 'phase' ? ['vapor','liquid','mixed','unknown'].includes(value) : identifier.test(value));

function createDraft(unit) {
  if (!unit || !Array.isArray(unit.ports)) throw new Error('设备或端口无效');
  return {process_role:unit.process_role || '',ports:unit.ports.map(p=>({id:p.id,
    process_role:p.process_role || '',service:p.service || '',phase:p.phase || ''}))};
}

function updateField(target,field,value,reason) {
  const previous = target.field_provenance?.[field] || {};
  const hadValue = Object.hasOwn(target,field);
  const original = previous.original_json ?? (hadValue ? JSON.stringify(target[field]) : 'null');
  const originalOrigin = previous.original_origin ?? previous.origin ?? 'unknown';
  const originalReference = previous.original_source_reference ?? previous.source_reference;
  if (value === '') delete target[field]; else target[field] = value;
  target.field_provenance = {...target.field_provenance,[field]:{origin:'manual',source_reference:reason,
    original_json:original,original_origin:originalOrigin,...(originalReference ? {original_source_reference:originalReference} : {})}};
}

function applyDraft(unit,draft,reason) {
  if (!unit || !draft || !Array.isArray(unit.ports) || !Array.isArray(draft.ports) ||
      draft.ports.length !== unit.ports.length || draft.ports.some((p,i)=>p.id !== unit.ports[i].id))
    throw new Error('设备端口已变化，请重新填写。');
  const role = typeof draft.process_role === 'string' ? draft.process_role.trim() : null;
  if (role === null || !valid('process_role',role)) throw new Error('设备用途须为 80 字内的英文、数字、点、横线或下划线编码。');
  const edits = draft.ports.map(port=>Object.fromEntries(fields.map(field=>[field,
    typeof port[field] === 'string' ? port[field].trim() : null])));
  if (edits.some(port=>fields.some(field=>port[field] === null || !valid(field,port[field]))))
    throw new Error('端口用途、介质侧或相态无效，请检查后重试。');
  const changed = role !== (unit.process_role || '') || unit.ports.some((p,i)=>fields.some(field=>edits[i][field] !== (p[field] || '')));
  if (!changed) throw new Error('工艺语义没有变化。');
  if (typeof reason !== 'string' || !reason.trim() || reason.trim().length > 500) throw new Error('请填写 500 字内的工艺依据。');
  const result=structuredClone(unit), reference=reason.trim();
  if (role !== (unit.process_role || '')) updateField(result,'process_role',role,reference);
  for (let i=0;i<unit.ports.length;i++) for (const field of fields)
    if (edits[i][field] !== (unit.ports[i][field] || '')) updateField(result.ports[i],field,edits[i][field],reference);
  return result;
}
module.exports = {createDraft,applyDraft};
