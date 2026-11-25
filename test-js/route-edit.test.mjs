import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
const { validRoute } = createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/route-edit.js');
const { proposeChange } = createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/change-proposal.js');
test('rejects unknown streams, invalid points and excessive route sizes', () => {
  const model = { streams: [{ id: 's1' }] };
  assert.equal(validRoute(model, 'stream:s1', [{ x: 3, y: 5 }]), true);
  assert.equal(validRoute(model, 'stream:other', []), false);
  assert.equal(validRoute(model, 'stream:s1', [{ x: NaN, y: 0 }]), false);
  assert.equal(validRoute(model, 'stream:s1', [{ x: 1000001, y: 0 }]), false);
  assert.equal(validRoute(model, 'stream:s1', [{ x: 1, y: 0, z: 0 }]), false);
  assert.equal(validRoute(model, 'stream:s1', Array.from({ length: 1001 }, () => ({ x: 0, y: 0 }))), false);
});
test('自然语言折点提案只接受明确坐标，保留已有路线和物流端点',()=>{
  const model={units:[],streams:[{id:'s1',tag:'117',from:{unit_id:'u',port_id:'out'},to:null}]},routes={'stream:s1':[{x:1,y:2}]};
  const positions={'unit:u':{x:10,y:10}},before=structuredClone(model),result=proposeChange('把物流 117 的折点设为 300,400；500,400',model,positions, {},{routes});
  assert.deepEqual(result,{operation:'route-vertices',kind:'stream',id:'s1',before:[{x:1,y:2}],after:[{x:300,y:400},{x:500,y:400}]});
  assert.deepEqual(model,before);assert.deepEqual(routes['stream:s1'],[{x:1,y:2}]);
  assert.throws(()=>proposeChange('把物流 117 的折点设为 合适的位置',model,positions, {},{routes}),/明确填写/);
  assert.throws(()=>proposeChange('把物流 117 的折点设为 1000001,2',model,positions, {},{routes}),/坐标无效/);
  assert.throws(()=>proposeChange('把物流 117 的折点设为 1,2',model,positions, {},{routes}),/没有变化/);
  assert.throws(()=>proposeChange('把物流 117 的折点设为 1,2',model,{}, {},{routes}),/尚未准备好/);
});
test('自然语言恢复指定物流自动走线，只提出删除该物流折点',()=>{
  const model={units:[],streams:[{id:'s1',tag:'117',from:{unit_id:'u',port_id:'out'},to:null}]},positions={'unit:u':{x:10,y:10}};
  const routes={'stream:s1':[{x:1,y:2}],'stream:s2':[{x:3,y:4}]},before=structuredClone(routes);
  assert.deepEqual(proposeChange('把物流 117 的路线恢复为自动走线',model,positions,{}, {routes}),
    {operation:'route-reset',kind:'stream',id:'s1',before:[{x:1,y:2}],after:null});
  assert.deepEqual(routes,before);
  assert.throws(()=>proposeChange('把物流 117 恢复自动走线',model,positions,{}, {routes:{}}),/已经使用/);
  assert.throws(()=>proposeChange('不要把物流 117 恢复自动走线',model,positions,{}, {routes}));
});
