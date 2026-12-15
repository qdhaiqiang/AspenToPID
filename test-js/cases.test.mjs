import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createValidator, checkSyntheticBalance } from '../scripts/case-validation.mjs';

const schema = JSON.parse(await readFile('schema/aspen-result.schema.json', 'utf8'));
const valid = JSON.parse(await readFile('fixtures/synthetic/fine-methanol-water.json', 'utf8'));
const validate = createValidator(schema);

test('合成案例通过结构、引用与质量守恒检查', () => {
  assert.equal(validate(valid).valid, true);
  assert.deepEqual(checkSyntheticBalance(valid), []);
});
test('跨线样式只接受已支持的图面规则', () => {
  for (const style of ['gap', 'jump']) assert.equal(validate({...valid,drawing_rules:{crossing_style:style}}).valid,true);
  assert.equal(validate({...valid,drawing_rules:{crossing_style:'invented'}}).valid,false);
});
test('设备专属图例绑定需要明确设备、图例和选择依据', () => {
  const value = structuredClone(valid);
  value.drawing_rules = {unit_symbols:{'exchanger-01':{symbol_id:'heat-alt',source_reference:'客户图例'}}};
  assert.equal(validate(value).valid, true);
  for (const binding of [{symbol_id:'heat-alt'}, {symbol_id:'heat-alt',source_reference:' '},
    {symbol_id:'heat-alt',source_reference:'客户图例',extra:true}]) {
    value.drawing_rules.unit_symbols['exchanger-01'] = binding;
    assert.equal(validate(value).valid, false);
  }
});
test('当前客户端拒绝尚未支持的支路模型版本和新字段', () => {
  const versionOnly = structuredClone(valid);
  versionOnly.schema_version = '0.3.0';
  assert.equal(validate(versionOnly).valid, false);
  const candidate = {...versionOnly, junctions: []};
  const result = validate(candidate);
  assert.equal(result.valid, false);
  assert.ok(result.errors.some(error => error.includes('schema_version')));
  assert.ok(result.errors.some(error => error.includes('junctions')));
  assert.equal(validate(valid).valid, true);
});
test('未知端口和组分不会被静默接受', () => {
  const value = structuredClone(valid);
  value.streams[0].to.port_id = 'missing';
  value.streams[0].mass_fractions = { unknown: 1 };
  const result = validate(value);
  assert.equal(result.valid, false);
  assert.ok(result.errors.some(e => e.includes('未知组分')));
  assert.ok(result.errors.some(e => e.includes('端口')));
  assert.ok(result.errors.some(e => e.includes('/streams/0/to')));
  assert.ok(result.errors.some(e => e.includes('/streams/0/mass_fractions/unknown')));
});
test('导入时拒绝两端均为界外的物流，并指出物流路径', () => {
  const value = structuredClone(valid);
  value.streams[0].from = null;
  value.streams[0].to = null;
  const result = validate(value);
  assert.equal(result.valid, false);
  assert.ok(result.errors.some(error => error.includes('/streams/0') && error.includes('两端不能同时为界外')));
});
test('重复标识和端口占用指出两处位置', () => {
  const value = structuredClone(valid);
  value.units[1].id = value.units[0].id;
  value.streams[1].from = value.streams[0].to;
  const errors = validate(value).errors;
  assert.ok(errors.some(e => e.includes('重复 ID') && e.includes('/units/1/id') && e.includes('/units/0/id')));
  assert.ok(errors.some(e => e.includes('占用') && e.includes('/streams/1/from') && e.includes('/streams/0/to')));
});
test('错误的组分平衡不会被误认为真实模拟结果', () => {
  const value = structuredClone(valid);
  value.streams[1].mass_fractions = { methanol: 0.8, water: 0.2 };
  assert.equal(validate(value).valid, true);
  assert.ok(checkSyntheticBalance(value).length > 0);
});
test('合成案例不能伪装成已收敛的 Aspen 数据', () => {
  const value = structuredClone(valid);
  value.simulation.run_status = 'converged';
  assert.equal(validate(value).valid, false);
});

test('导入时指出空白或超长名称，避免保存时才被服务端拒绝', () => {
  for (const [change, path] of [
    [v => { v.title = '  '; }, '/title'],
    [v => { v.units[0].name = 'x'.repeat(201); }, '/units/0/name'],
    [v => { v.components[0].name = '\n'; }, '/components/0/name'],
    [v => { v.streams[0].name = 'x'.repeat(201); }, '/streams/0/name'],
  ]) {
    const value = structuredClone(valid);
    change(value);
    const result = validate(value);
    assert.equal(result.valid, false);
    assert.ok(result.errors.some(error => error.includes(path)));
  }
});

test('导入工况数值范围与服务端一致，并保留待定与零流量', () => {
  for (const [field, number] of [['temperature_k',1e-7],['temperature_k',1e12+1],
    ['pressure_pa_abs',1e-7],['pressure_pa_abs',1e15+1],['mass_flow_kg_h',1e15+1]]) {
    const value=structuredClone(valid);
    value.streams[0][field]=number;
    const result=validate(value);
    assert.equal(result.valid,false);
    assert.ok(result.errors.some(error=>error.includes(`/streams/0/${field}`)));
  }
  const pending=structuredClone(valid);
  pending.streams[0].temperature_k=null;
  pending.streams[0].pressure_pa_abs=null;
  pending.streams[0].mass_flow_kg_h=0;
  assert.equal(validate(pending).valid,true);
});

test('连续精馏案例质量守恒且重复设备或物流位号被拒绝', async () => {
  const demo = JSON.parse(await readFile('fixtures/synthetic/continuous-methanol-water-demo.json', 'utf8'));
  assert.equal(validate(demo).valid, true);
  assert.deepEqual(checkSyntheticBalance(demo), []);
  const duplicate = structuredClone(demo);
  duplicate.units[1].tag = duplicate.units[0].tag.toLowerCase();
  assert.equal(validate(duplicate).valid, false);
});

test('图外描述只属于其明确的界外端，并保留来源字段', () => {
  const value=structuredClone(valid);
  value.streams[0].boundary={side:'from',material:'混合原料',location:'上游',area:'ISBL'};
  value.streams[0].field_provenance={boundary:{origin:'imported',source_reference:'参考连接表'}};
  assert.equal(validate(value).valid,true);
  value.streams[0].boundary.side='to';assert.equal(validate(value).valid,false);
  value.streams[0].boundary.side='from';value.streams[0].boundary.area='UNKNOWN';assert.equal(validate(value).valid,false);
});

test('设备工程规格导入校验：来源必填、未知字段与越界数值被拒绝', () => {
  const value = structuredClone(valid);
  value.units[0].engineering_specs = {
    material: { value: 'S30408', source_reference: '设备数据表' },
    inner_diameter_mm: { value: 1200, source_reference: '设备数据表' },
    tray_count: { value: 32, source_reference: '塔内件图' },
  };
  assert.equal(validate(value).valid, true);
  const cases = [
    specs => { specs.material = { value: 'S30408' }; },
    specs => { specs.tray_count = { value: 32.5, source_reference: 'x' }; },
    specs => { specs.tray_count = { value: 1001, source_reference: 'x' }; },
    specs => { specs.inner_diameter_mm = { value: 1200, source_reference: ' ' }; },
    specs => { specs.unknown_field = { value: 1, source_reference: 'x' }; },
  ];
  for (const mutate of cases) {
    const broken = structuredClone(value);
    mutate(broken.units[0].engineering_specs);
    assert.equal(validate(broken).valid, false);
  }
  const empty = structuredClone(value);
  empty.units[0].engineering_specs = {};
  assert.equal(validate(empty).valid, false);
});
