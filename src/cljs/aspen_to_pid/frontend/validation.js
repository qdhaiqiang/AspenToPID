/* 浏览器与 Node 共用的 JSON Schema 和引用校验。 */
const Ajv2020 = require('ajv/dist/2020.js').default;

function describeError(error) {
  const path = error.instancePath || '/';
  if (error.keyword === 'required') return `${path} 缺少必填字段 ${error.params.missingProperty}`;
  if (error.keyword === 'additionalProperties') return `${path} 存在不支持的字段 ${error.params.additionalProperty}`;
  if (error.keyword === 'type') return `${path} 数据类型应为 ${error.params.type}`;
  if (error.keyword === 'enum' || error.keyword === 'const') return `${path} 的取值不符合约定`;
  if (error.keyword === 'minimum') return `${path} 不能小于 ${error.params.limit}`;
  if (error.keyword === 'maximum') return `${path} 不能大于 ${error.params.limit}`;
  if (error.keyword === 'maxLength') return `${path} 长度不能超过 ${error.params.limit}`;
  if (error.keyword === 'pattern') return `${path} 的内容不符合约定格式`;
  if (error.keyword === 'not' && /^\/streams\/\d+$/.test(path)) return `${path} 两端不能同时为界外，至少一端必须连接设备端口`;
  return `${path} 格式不符合要求（${error.keyword}）`;
}

function createValidator(schema) {
  const validate = new Ajv2020({ allErrors: true, strict: true }).compile(schema);
  return data => {
    if (!validate(data)) {
      const errors = validate.errors.slice(0, 10).map(describeError);
      if (validate.errors.length > 10) errors.push(`另有 ${validate.errors.length - 10} 项错误`);
      return { valid: false, errors };
    }
    const errors = [];
    const review = data.engineering_basis?.review?.professional;
    if (review?.date) {
      const day = new Date(review.date);
      if (!Number.isFinite(day.getTime()) || day.toISOString().slice(0,10) !== review.date)
        errors.push('项目基准日无效');
    }
    const records = review?.records || [];
    if (records.some(r => r.result === 'verified' && ['CN-CAUSE','CN-DRAIN','CN-RELIEF','CN-SIS','AQ-MON','AQ-HOT','AQ-SOL','AQ-VAC','AQ-PID','AQ-SRS','AQ-MOC','AQ-PACK','AQ-AIR','AQ-TRIP','AQ-GAS','AQ-FLARE'].includes(r.rule) && !r.detail))
      errors.push('核对记录缺少动作、去向或安全功能资料');
    if (new Set(records.map(r => JSON.stringify([r.rule,r.object]))).size !== records.length)
      errors.push('同一专业检查对象不能重复登记');
    // Keep the import boundary aligned with the server's text? contract.
    // Otherwise the browser accepts a case that cannot be saved as a drawing.
    const validName = (value, path) => {
      if (!value.trim() || value.length > 200) errors.push(`${path} 必须包含非空白字符且不超过 200 个字符`);
    };
    validName(data.title, '/title');
    for (const key of ['components', 'units', 'streams']) {
      data[key].forEach((item, index) => validName(item.name, `/${key}/${index}/name`));
    }
    const unique = (items, type, path) => {
      const ids = new Map();
      items.forEach((item, index) => {
        if (ids.has(item.id)) errors.push(`${path}/${index}/id ${type}: 重复 ID ${item.id}（首次出现于 ${path}/${ids.get(item.id)}/id）`);
        else ids.set(item.id, index);
      });
    };
    unique(data.components, '组分', '/components'); unique(data.units, '单元', '/units'); unique(data.streams, '物流', '/streams');
    for (const [items, type, path] of [[data.units, '设备', '/units'], [data.streams, '物流', '/streams']]) {
      const tags = new Map();
      items.forEach((item,index) => {
        if (item.tag == null) return;
        const tag = item.tag.trim().toUpperCase();
        if (tags.has(tag)) errors.push(`${path}/${index}/tag ${type}: 位号重复（首次出现于 ${path}/${tags.get(tag)}/tag）`);
        else tags.set(tag,index);
      });
    }
    const components = new Set(data.components.map(c => c.id));
    const units = new Map(data.units.map(u => [u.id, u]));
    const usedPorts = new Map();
    data.units.forEach((unit,index) => unique(unit.ports, `单元 ${unit.id} 端口`, `/units/${index}/ports`));
    for (const [index, s] of data.streams.entries()) {
      if (s.boundary && ((s.from && s.to) || (s.from == null ? s.boundary.side !== "from" : s.boundary.side !== "to"))) errors.push(`/streams/${index}/boundary 与图外连接端不一致`);
      for (const [field, minimum, maximum] of [['temperature_k', 1e-6, 1e12], ['pressure_pa_abs', 1e-6, 1e15], ['mass_flow_kg_h', 0, 1e15]]) {
        const value = s[field];
        if (value != null && (!Number.isFinite(value) || value < minimum || value > maximum))
          errors.push(`/streams/${index}/${field} 超出允许范围 ${minimum}–${maximum}`);
      }
      if (s.mass_fractions != null) {
        const sum = Object.values(s.mass_fractions).reduce((a, b) => a + b, 0);
        if (Math.abs(sum - 1) > 1e-8) errors.push(`/streams/${index}/mass_fractions ${s.id}: 质量分数之和不是 1`);
        for (const id of Object.keys(s.mass_fractions)) if (!components.has(id)) errors.push(`/streams/${index}/mass_fractions/${id} ${s.id}: 未知组分 ${id}`);
      }
      for (const [side, direction] of [['from', 'out'], ['to', 'in']]) {
        const e = s[side]; if (!e) continue;
        const unit = units.get(e.unit_id);
        const port = unit && unit.ports.find(p => p.id === e.port_id);
        if (!port || port.direction !== direction) errors.push(`/streams/${index}/${side} ${s.id}: ${side} 端口不存在或方向不正确`);
        const key = `${e.unit_id}/${e.port_id}`;
        if (usedPorts.has(key)) errors.push(`/streams/${index}/${side} ${s.id}: 端口 ${key} 被多条物流占用（首次出现于 ${usedPorts.get(key)}）`);
        else usedPorts.set(key, `/streams/${index}/${side}`);
      }
    }
    if (data.provenance.origin === 'synthetic' && data.simulation.run_status !== 'synthetic') errors.push('合成数据必须标记为 synthetic');
    return { valid: errors.length === 0, errors };
  };
}

function checkSyntheticBalanceDetails(data, tolerance = 1e-6) {
  if (data.provenance.origin !== 'synthetic') throw new Error('此检查仅用于合成测试样例');
  const errors = [], skipped = [];
  for (const unit of data.units) {
    const ins = data.streams.filter(s => s.to && s.to.unit_id === unit.id);
    const outs = data.streams.filter(s => s.from && s.from.unit_id === unit.id);
    if (!ins.length || !outs.length) continue;
    if (!data.components.length || [...ins, ...outs].some(s => s.mass_flow_kg_h == null || s.mass_fractions == null)) {
      skipped.push(`${unit.id}: 流量或组成待定，未进行质量平衡检查`); continue;
    }
    for (const component of data.components) {
      if ([...ins, ...outs].some(s => !Object.hasOwn(s.mass_fractions, component.id))) {
        skipped.push(`${unit.id}: ${component.id} 组成待定，未进行该组分质量平衡检查`); continue;
      }
      const total = streams => streams.reduce((n, s) => n + s.mass_flow_kg_h * s.mass_fractions[component.id], 0);
      if (Math.abs(total(ins) - total(outs)) > tolerance) errors.push(`${unit.id}: ${component.id} 质量不平衡`);
    }
  }
  return { errors, skipped };
}
function checkSyntheticBalance(data, tolerance = 1e-6) { return checkSyntheticBalanceDetails(data,tolerance).errors; }
module.exports = { createValidator, checkSyntheticBalance, checkSyntheticBalanceDetails };
