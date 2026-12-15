import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import drawingBasis from '../src/cljs/aspen_to_pid/frontend/drawing-basis.js';
import { createValidator } from '../scripts/case-validation.mjs';

const model = JSON.parse(await readFile('fixtures/synthetic/continuous-methanol-water-demo.json', 'utf8'));
const schema = JSON.parse(await readFile('schema/aspen-result.schema.json', 'utf8'));

test('绘图依据明确显示未绑定或已变化的图例绘图指纹', () => {
  const { rendererFingerprint } = createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/symbol-fingerprint.js');
  const unit = model.units[0];
  const symbol = { id: 'custom', kind: unit.type, name: '合成图例', shape: 'rect', source: '测试',
    catalog: { usage_declaration: { status: 'project-allowed', covers: {} } } };
  const state = () => drawingBasis.basis({ case: model, symbols: [symbol], mapping: { [unit.type]: 'custom' } }).equipment[0].symbol.usage_state;
  assert.equal(state(), 'renderer-unverified');
  symbol.catalog.usage_declaration.covers.renderer_fingerprint = rendererFingerprint;
  assert.equal(state(), 'project-allowed');
  symbol.catalog.usage_declaration.covers.renderer_fingerprint = '0'.repeat(64);
  assert.equal(state(), 'renderer-unverified');
});

test('绘图依据以实例端口和物流为准，未登记图例不冒充已审核', () => {
  const unit = model.units[0];
  const report = drawingBasis.basis({ case: model, symbols: [{ id: 'custom', kind: unit.type, name: '用户图例', shape: 'rect', source: '自绘' }], mapping: { [unit.type]: 'custom' } });
  assert.equal(report.equipment[0].symbol.registry_match, false);
  assert.equal(report.equipment[0].symbol.review_status, 'unreviewed');
  assert.deepEqual(report.equipment[0].ports.map(p => p.id), unit.ports.map(p => p.id));
  assert.deepEqual(report.streams[0].from, model.streams[0].from);
  assert.ok(report.unresolved.some(x => x.includes('未登记或已修改')));
  assert.ok(report.unresolved.some(x => x.includes('字段来源')));
});

test('CAS 格式和校验位异常提示，不改写输入也不将通过视为身份确认', () => {
  const value=structuredClone(model);
  value.components[0].cas='67-56-2';
  value.components[1].cas=null;
  const before=structuredClone(value);
  let report=drawingBasis.basis({case:value,symbols:[],mapping:{}});
  assert.ok(report.unresolved.some(item=>item.includes(value.components[0].id) && item.includes('CAS 号格式或校验位')));
  assert.ok(!report.unresolved.some(item=>item.includes(value.components[1].id) && item.includes('CAS 号格式或校验位')));
  assert.deepEqual(value,before);
  value.components[0].cas='67-56-1';
  report=drawingBasis.basis({case:value,symbols:[],mapping:{}});
  assert.ok(!report.unresolved.some(item=>item.includes(value.components[0].id) && item.includes('CAS 号格式或校验位')));
});

test('模拟状态与案例、组分来源缺失时提示，不推定用户数据已验证', () => {
  const value=structuredClone(model);
  value.provenance.origin='manual';
  value.simulation.run_status='not-converged';
  value.simulation.property_method=null;
  const report=drawingBasis.basis({case:value,symbols:[],mapping:{}});
  assert.ok(report.unresolved.some(item=>item.includes('案例名称') && item.includes('来源')));
  assert.ok(report.unresolved.some(item=>item.includes(`${value.components[0].id}/name`)));
  assert.ok(report.unresolved.some(item=>item.includes('not-converged')));
  assert.ok(report.unresolved.some(item=>item.includes('物性方法待定')));
  assert.equal(report.simulation.run_status,'not-converged');
  value.provenance.origin='aspen-export'; value.simulation.run_status='converged';
  const declared=drawingBasis.basis({case:value,symbols:[],mapping:{}});
  assert.ok(declared.unresolved.some(item=>item.includes('由输入方声明') && item.includes('未核对原始 Aspen')));
});

test('工况字段可保存人工来源及原值，不接受未知来源和字段', () => {
  const item = structuredClone(model);
  item.streams[0].field_provenance = { temperature_k: { origin: 'manual', original_value: null, original_origin: 'unknown' } };
  const validate = createValidator(schema);
  assert.equal(validate(item).valid, true);
  item.streams[0].field_provenance.temperature_k.origin = 'guessed';
  assert.equal(validate(item).valid, false);
  item.streams[0].field_provenance = { arbitrary: { origin: 'manual' } };
  assert.equal(validate(item).valid, false);
});

test('文字提案只产生唯一的名称变更，不执行语义或任意指令', async () => {
  const { default: proposal } = await import('../src/cljs/aspen_to_pid/frontend/change-proposal.js');
  const unit = model.units[0];
  const plan = proposal.proposeRename(`把设备 ${unit.id} 名称改为 塔体草稿`, model);
  assert.deepEqual(plan, { kind: 'unit', id: unit.id, before: unit.name, after: '塔体草稿' });
  assert.equal(model.units[0].name, unit.name);
  assert.throws(() => proposal.proposeRename('删除所有设备', model));
  const ambiguous = structuredClone(model);
  ambiguous.units[1].tag = ambiguous.units[0].id;
  assert.throws(() => proposal.proposeRename(`把设备 ${unit.id} 名称改为 塔体草稿`, ambiguous));
});

test('平移提案要求唯一设备、明确距离和实际画布位置', async () => {
  const { default: proposal } = await import('../src/cljs/aspen_to_pid/frontend/change-proposal.js');
  const id = model.units[0].id;
  const positions = { [`unit:${id}`]: { x: 100, y: 80 } };
  assert.deepEqual(proposal.proposeChange(`把设备 ${id} 向右移动 50`, model, positions),
    { operation: 'move', kind: 'unit', id, before: { x: 100, y: 80 }, after: { x: 150, y: 80 } });
  assert.throws(() => proposal.proposeChange(`把设备 ${id} 向右移动 50`, model, {}));
  assert.throws(() => proposal.proposeChange(`把设备 ${id} 向右移动 10001`, model, positions));
  assert.throws(() => proposal.proposeChange(`把设备 ${id} 移到另一台设备上方`, model, positions));
});

test('工程依据允许带来源说明的人工记录，投影和契约不接受未知字段', () => {
  const value = structuredClone(model);
  value.engineering_basis = { utilities: '冷却水：来源待核对', controls: '待定' };
  assert.equal(createValidator(schema)(value).valid, true);
  const report = drawingBasis.basis({ case: value, symbols: [], mapping: {} });
  assert.equal(report.engineering_basis.utilities, '冷却水：来源待核对');
  value.engineering_basis.extra = '不支持';
  assert.equal(createValidator(schema)(value).valid, false);
});

test('相同显式图面端口位置被列为待核对，不改变模型', () => {
  const value = structuredClone(model);
  const ports = value.units[0].ports;
  ports[1].side = ports[0].side;
  ports[1].offset = ports[0].offset;
  const before = structuredClone(value);
  const report = drawingBasis.basis({ case: value, symbols: [], mapping: {} });
  assert.ok(report.unresolved.some(message => message.includes('相同图面端口位置')));
  assert.deepEqual(value, before);
});

test('图例锚点仅在标识、方向和实际图面坐标一致时匹配', () => {
  const value = structuredClone(model);
  const unit = value.units[0], port = unit.ports[0];
  const symbol = {id:'tower-test',kind:unit.type,name:'测试图例',shape:'rect',source:'测试',
    catalog:{port_definitions:[{id:'inlet',direction:port.direction,side:'left',offset:0.5}]}};
  Object.assign(port,{side:'left',offset:0.5,symbol_binding:{symbol_id:symbol.id,port_id:'inlet'}});
  const snapshot = {case:value,symbols:[symbol],mapping:{[unit.type]:symbol.id}};
  assert.equal(createValidator(schema)(value).valid,true);
  assert.equal(drawingBasis.basis(snapshot).equipment[0].ports[0].binding_status,'matched');
  port.offset = 0.6;
  assert.equal(drawingBasis.basis(snapshot).equipment[0].ports[0].binding_status,'mismatch');
  port.offset = 0.5; port.symbol_binding.symbol_id='different';
  assert.equal(drawingBasis.basis(snapshot).equipment[0].ports[0].binding_status,'mismatch');
  delete port.symbol_binding;
  assert.equal(drawingBasis.basis(snapshot).equipment[0].ports[0].binding_status,'unbound');
});

test('逐次修改记录保留之前和之后，且不会把缺失值当成 null', async () => {
  const { default: journal } = await import('../src/cljs/aspen_to_pid/frontend/change-journal.js');
  const changes = journal.changes({unit:{name:'原塔'}}, {unit:{name:'新塔',tag:null}});
  assert.deepEqual(changes.map(x=>x.path), [['unit','name'],['unit','tag']]);
  assert.equal(changes[0].before_json, '"原塔"');
  assert.equal(changes[0].after_json, '"新塔"');
  assert.equal(changes[1].before_present,false);
  assert.equal(changes[1].after_json,'null');
  assert.throws(()=>journal.changes({x:'a'}, {x:'b'.repeat(4001)}), /无法完整记录/);
});

test('文字提案要求明确工况和单位，保留待定并检查合成平衡', async () => {
  const {default: proposal}=await import('../src/cljs/aspen_to_pid/frontend/change-proposal.js');
  const stream=model.streams[0];
  const temperature=proposal.proposeChange(`把物流 ${stream.id} 温度设为 25 C`,model,{});
  assert.equal(temperature.field,'temperature_k'); assert.equal(temperature.after,298.15);
  assert.throws(()=>proposal.proposeChange(`把物流 ${stream.id} 绝压设为 100`,model,{}),/单位/);
  assert.throws(()=>proposal.proposeChange(`把物流 ${stream.id} 绝压设为 100 kPa`,model,{}));
  assert.throws(()=>proposal.proposeChange(`把物流 ${stream.id} 质量流量设为 999 kg/h`,model,{}),/不守恒/);
  assert.equal(proposal.proposeChange(`把物流 ${stream.id} 质量流量设为 待定`,model,{}).after,null);
});

test('位号和标注提案检查冲突、范围与当前画布位置', async () => {
  const {default: proposal}=await import('../src/cljs/aspen_to_pid/frontend/change-proposal.js');
  const unit=model.units[0], stream=model.streams[0];
  assert.equal(proposal.proposeChange(`把设备 ${unit.id} 位号改为 T-999`,model,{}).after,'T-999');
  assert.throws(()=>proposal.proposeChange(`把设备 ${unit.id} 位号改为 ${model.units[1].tag}`,model,{}),/使用/);
  const positions={ [`stream:${stream.id}`]:{distance:0.5,offset:10} };
  assert.deepEqual(proposal.proposeChange(`把物流 ${stream.id} 标注偏移设为 30`,model,{},positions).after,{distance:0.5,offset:30});
  assert.throws(()=>proposal.proposeChange(`把物流 ${stream.id} 标注偏移设为 1001`,model,{},positions),/1000/);
});

test('设计条件独立于物流工况，必须显式提供正数和依据', () => {
  const value=structuredClone(model);
  value.units[0].design_conditions={temperature_k:{value:420,source_reference:'工程师给定'}};
  const validate=createValidator(schema);
  assert.equal(validate(value).valid,true);
  assert.equal(drawingBasis.basis({case:value,symbols:[],mapping:{}}).equipment[0].design_conditions.temperature_k.value,420);
  assert.notEqual(value.streams[0].temperature_k,420);
  for (const bad of [{temperature_k:{value:0,source_reference:'x'}},{temperature_k:{value:420,source_reference:' '}},
                     {temperature_k:{value:420}},{pressure_pa_abs:{value:-1,source_reference:'x'}},{}]) {
    value.units[0].design_conditions=bad;assert.equal(validate(value).valid,false);
  }
});

test('仅在相同身份作用域提示大小写碰撞，并保留原标识', () => {
  const value=structuredClone(model);
  const first=value.units[0], firstStream=value.streams[0], firstComponent=value.components[0];
  value.components.push({...firstComponent,id:firstComponent.id.toUpperCase()});
  value.units.push({...structuredClone(first),id:first.id.toUpperCase()});
  first.ports.push({...first.ports[0],id:first.ports[0].id.toUpperCase()});
  value.streams.push({...structuredClone(firstStream),id:firstStream.id.toUpperCase()});
  const before=structuredClone(value);
  const warnings=drawingBasis.basis({case:value,symbols:[],mapping:{}}).unresolved.filter(x=>x.includes('ID 仅大小写不同'));
  assert.equal(warnings.length,4);
  assert.ok(warnings.some(x=>x.includes(`设备 ${first.id} 的端口`)));
  assert.deepEqual(value,before);
  assert.ok(!drawingBasis.basis({case:model,symbols:[],mapping:{}}).unresolved.some(x=>x.includes('ID 仅大小写不同')));
});

test('本地文字提案长度限制阻止会下溢为零的超长小数', async () => {
  const {default: proposal}=await import('../src/cljs/aspen_to_pid/frontend/change-proposal.js');
  const manual=structuredClone(model);manual.provenance.origin='manual';
  const safe=`0.${'0'.repeat(270)}1`, underflow=`0.${'0'.repeat(324)}1`;
  const result=proposal.proposeChange(`把物流 feed 质量流量设为 ${safe} kg/h`,manual,{});
  assert.ok(result.after>0);
  assert.throws(()=>proposal.proposeChange(`把物流 feed 质量流量设为 ${underflow} kg/h`,manual,{}),/过长/);
  assert.equal(manual.streams[0].mass_flow_kg_h,model.streams[0].mass_flow_kg_h);
});
test('理论级数来源的历史塔板数需要复核，人工塔板数不误报', () => {
  const value = structuredClone(model);
  value.units[0].engineering_specs = {tray_count:{value:20,source_reference:'sha256:abc / requested_input/theoretical_stages'}};
  const inspect = () => drawingBasis.basis({case:value,symbols:[],mapping:{}}).unresolved;
  assert.ok(inspect().some(message => message.includes('不能直接视为实际塔板数')));
  value.units[0].engineering_specs.tray_count.source_reference = '塔内件图';
  assert.ok(!inspect().some(message => message.includes('不能直接视为实际塔板数')));
  assert.equal(value.units[0].engineering_specs.tray_count.value,20);
});
test('填料段级数倒置时提示核对，不自动改写输入', () => {
  const value=structuredClone(model);
  value.candidate_scheme={module_basis:{packing_sections:{value:[{stage_from:7,stage_to:2}]}}};
  const issues=drawingBasis.basis({case:value,symbols:[],mapping:{}}).unresolved;
  assert.ok(issues.some(message=>message.includes('起始级大于结束级')));
  assert.equal(value.candidate_scheme.module_basis.packing_sections.value[0].stage_from,7);
});
test('静态模块标注与结构化依据不一致时提示，删除标注不会误报', () => {
  const value=structuredClone(model);
  value.candidate_scheme={module_basis:{condenser_duty_kw:{value:-12},theoretical_stages:{value:20},
    packing_sections:{value:[{stage_from:2,stage_to:6}]}}};
  const annotations=[{id:'candidate-condenser-duty',kind:'text',text:'Aspen 模块冷凝负荷 -12 kW'},
    {id:'candidate-column-basis',kind:'text',text:'Aspen 输入：20 理论级；填料段 2–6级（图示待核）'}];
  const issues=()=>drawingBasis.basis({case:value,symbols:[],mapping:{},annotations}).unresolved;
  assert.ok(!issues().some(x=>x.includes('标注与结构化依据不一致')));
  value.candidate_scheme.module_basis.condenser_duty_kw.value=-13;
  value.candidate_scheme.module_basis.packing_sections.value[0].stage_to=7;
  assert.equal(issues().filter(x=>x.includes('标注与结构化依据不一致')).length,2);
  annotations.length=0;
  assert.ok(!issues().some(x=>x.includes('标注与结构化依据不一致')));
});
