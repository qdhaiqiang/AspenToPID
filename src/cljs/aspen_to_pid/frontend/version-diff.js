// Compare saved snapshots by stable object ID, not array position.
function compareSnapshots(before, after) {
  const changes = [];
  const add = (sheet, kind, id, field, oldValue, newValue) => {
    if (JSON.stringify(oldValue) !== JSON.stringify(newValue))
      changes.push({ sheet, kind, id, field, before: oldValue, after: newValue });
  };
  const comparePage = (sheet, a = {}, b = {}) => {
    for (const [kind, key, fields] of [
      ['unit', 'units', ['name', 'tag', 'type', 'ports', 'design_conditions']],
      ['junction', 'junctions', ['name', 'ports', 'source']],
      ['stream', 'streams', ['name', 'tag', 'from', 'to', 'temperature_k', 'pressure_pa_abs', 'mass_flow_kg_h', 'mass_fractions']]
    ]) {
      const left = new Map((a.case?.[key] || []).map(x => [x.id, x]));
      const right = new Map((b.case?.[key] || []).map(x => [x.id, x]));
      for (const id of new Set([...left.keys(), ...right.keys()])) {
        if (!left.has(id) || !right.has(id)) add(sheet, kind, id, '对象', left.get(id) ?? null, right.get(id) ?? null);
        else for (const field of fields) add(sheet, kind, id, field, left.get(id)[field] ?? null, right.get(id)[field] ?? null);
      }
    }
    for (const field of ['positions', 'routes', 'label_offsets', 'annotations']) {
      if (field === 'annotations') { add(sheet, 'drawing', '', field, a[field] || [], b[field] || []); continue; }
      const left = a[field] || {}, right = b[field] || {};
      for (const id of new Set([...Object.keys(left), ...Object.keys(right)]))
        add(sheet, 'drawing', id, field, left[id] ?? null, right[id] ?? null);
    }
  };
  const a = before?.drawing_book?.sheets, b = after?.drawing_book?.sheets;
  if (a && b) {
    const left = new Map(a.map(s => [s.id, s])), right = new Map(b.map(s => [s.id, s]));
    for (const id of new Set([...left.keys(), ...right.keys()])) {
      if (!left.has(id) || !right.has(id)) add(id, 'sheet', id, '图页', left.get(id) ?? null, right.get(id) ?? null);
      else comparePage(id, left.get(id).snapshot, right.get(id).snapshot);
    }
  } else comparePage('当前页', before, after);
  return changes;
}
module.exports = { compareSnapshots };
