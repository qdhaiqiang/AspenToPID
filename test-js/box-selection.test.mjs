import test from 'node:test';
import assert from 'node:assert/strict';
import box from '../src/cljs/aspen_to_pid/frontend/box-selection.js';

test('window selection requires containment; crossing selection includes intersections', () => {
  const area={left:10,top:10,right:30,bottom:30};
  assert.equal(box.matches(area,{left:12,top:12,right:28,bottom:28},false),true);
  assert.equal(box.matches(area,{left:25,top:25,right:35,bottom:35},false),false);
  assert.equal(box.matches(area,{left:25,top:25,right:35,bottom:35},true),true);
  assert.equal(box.matches(area,{left:31,top:31,right:35,bottom:35},true),false);
});
