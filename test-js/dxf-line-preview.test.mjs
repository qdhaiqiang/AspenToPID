import test from 'node:test';
import assert from 'node:assert/strict';
import preview from '../src/cljs/aspen_to_pid/frontend/dxf-line-preview.js';

test('DXF 双线预览保持共同坐标和 CAD 的 Y 轴方向', () => {
  const result=preview.project({baseline:[[0,0],[100,0],[100,-100]],cad:[[0,0],[50,0],[50,-100],[100,-100]]});
  assert.deepEqual(result,{baseline:'85,10 215,10 215,140',cad:'85,10 150,10 150,140 215,140'});
});

test('拒绝无效、过多或退化的 DXF 线段预览', () => {
  for(const bad of [null,{}, {baseline:[[0,0],[0,0]],cad:[[0,0],[0,0]]},
    {baseline:[[0,0],[Infinity,0]],cad:[[0,0],[1,1]]},
    {baseline:Array(203).fill([0,0]),cad:[[0,0],[1,1]]},
    {baseline:[[0,0],[1000001,0]],cad:[[0,0],[1,1]]}]) assert.equal(preview.project(bad),null);
});
