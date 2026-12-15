import test from 'node:test';
import assert from 'node:assert/strict';
import semantics from '../src/cljs/aspen_to_pid/frontend/engineering-semantics.js';

test('编辑设备和端口语义保留身份、来源及原有拓扑',()=>{
  const unit={id:'E-1',name:'冷凝器',type:'heat-exchanger',process_role:'overhead-condenser',
    field_provenance:{process_role:{origin:'assumption',source_reference:'典型方案'}},
    ports:[{id:'vapor',direction:'in',side:'top',phase:'vapor',field_provenance:{phase:{origin:'assumption',source_reference:'候选'}}},
      {id:'liquid',direction:'out',side:'bottom'}]};
  const draft=semantics.createDraft(unit);
  draft.ports[0].phase='mixed'; draft.ports[1].service='process';
  const result=semantics.applyDraft(unit,draft,'工艺数据表');
  assert.equal(result.ports[0].phase,'mixed');
  assert.equal(result.ports[0].field_provenance.phase.origin,'manual');
  assert.equal(result.ports[0].field_provenance.phase.original_json,'"vapor"');
  assert.equal(result.ports[0].field_provenance.phase.original_source_reference,'候选');
  assert.equal(result.ports[1].service,'process');
  assert.equal(result.ports[1].side,'bottom');
  assert.equal(unit.ports[0].phase,'vapor');
  assert.equal(result.process_role,'overhead-condenser');
});

test('语义修改需要依据，拒绝非法相态和变化的端口',()=>{
  const unit={id:'T',ports:[{id:'in',direction:'in'}]},draft=semantics.createDraft(unit);
  draft.ports[0].phase='vapor';
  assert.throws(()=>semantics.applyDraft(unit,draft,''),/依据/);
  const invalid=structuredClone(draft);invalid.ports[0].phase='guess';
  assert.throws(()=>semantics.applyDraft(unit,invalid,'依据'),/无效/);
  draft.ports[0].id='other'; assert.throws(()=>semantics.applyDraft(unit,draft,'依据'),/端口已变化/);
});
