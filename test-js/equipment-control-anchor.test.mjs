import test from 'node:test';
import assert from 'node:assert/strict';
import anchor from '../src/cljs/aspen_to_pid/frontend/equipment-control-anchor.js';

test('设备测点使用轮廓而非设备包围框，设备移动时保持相对位置', () => {
  const unit={x:100,y:200,data:{engineeringGeometry:{paths:[[[20,20],[100,20],[120,40],[100,60],[20,60],[0,40],[20,20]]]}}};
  const tap={unit_id:'drum',side:'left',fraction:0.5,dx:-70,dy:-20};
  assert.deepEqual(anchor.placement(unit,tap),{base:{x:100,y:240},point:{x:30,y:220}});
  const moved={...unit,x:150,y:250};
  assert.deepEqual(anchor.placement(moved,tap),{base:{x:150,y:290},point:{x:80,y:270}});
  assert.deepEqual(anchor.project(moved,tap,{x:65,y:280}),{...tap,dx:-85,dy:-10});
});

test('没有可核对的设备轮廓时不猜测测点', () => {
  assert.equal(anchor.placement({x:0,y:0,data:{}},{side:'left',fraction:0.5,dx:-50,dy:0}),null);
  assert.equal(anchor.placement({x:0,y:0,data:{engineeringGeometry:{paths:[]}}},{side:'left',fraction:0.5,dx:0,dy:0}),null);
});
