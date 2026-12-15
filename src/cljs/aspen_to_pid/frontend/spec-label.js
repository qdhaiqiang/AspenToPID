/* 设备工程规格的图面摘要行：只显示已登记字段，留空不上图；依据留在表格与绘图依据，不上图面。 */
const specLabelFields = {
  'distillation-column': [['tray_count', '塔板数', '块'], ['inner_diameter_mm', '内径', 'mm'], ['material', null, null]],
  'heat-exchanger': [['heat_exchange_area_m2', '换热面积', 'm²'], ['material', null, null]],
  'pump': [['head_m', '扬程', 'm'], ['motor_power_kw', '功率', 'kW'], ['material', null, null]],
  'vessel': [['inner_diameter_mm', '内径', 'mm'], ['tangent_height_mm', '切线间高', 'mm'], ['material', null, null]]
};
const specLabelFallback = [['material', null, null], ['volume_m3', '容积', 'm³'], ['weight_operating_kg', '操作重量', 'kg']];

function specLabelText(unit) {
  const specs = unit && unit.engineering_specs;
  if (!specs || typeof specs !== 'object') return null;
  const fields = specLabelFields[unit.type] || specLabelFallback;
  const parts = [];
  for (const [field, label, unitName] of fields) {
    const entry = specs[field];
    if (!entry || entry.value == null || entry.value === '') continue;
    parts.push(label ? `${label} ${entry.value} ${unitName}` : `${entry.value}`);
  }
  return parts.length ? parts.join(' · ') : null;
}

module.exports = { specLabelText };
