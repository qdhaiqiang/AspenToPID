import test from 'node:test';
import assert from 'node:assert/strict';
import orientation from '../src/cljs/aspen_to_pid/frontend/boundary-orientation.js';

test('界外符号根据明确的输入输出端及当前设备位置转向，保留设备端口方向', () => {
  const attributes = {};
  let inputX = -200, outputX = 300;
  const boundary = getX => ({getData:()=>({entityKind:'boundary',boundaryTop:22,boundaryMid:39}),
    getBBox:()=>({x:getX(),width:160}),attr(key,value){if(value === undefined)return attributes[key];attributes[key]=value;}});
  const input = boundary(()=>inputX), output = boundary(()=>outputX);
  const unit = {getData:()=>({entityKind:'unit'}),getBBox:()=>({x:0,width:144})};
  const cells = {input,output,unit};
  const graph = {getCellById:id=>cells[id]};
  const incoming = {getSourceCellId:()=> 'input',getTargetCellId:()=> 'unit'};
  const outgoing = {getSourceCellId:()=> 'unit',getTargetCellId:()=> 'output'};
  const args = {startDirections:['top'],endDirections:['bottom']};
  assert.deepEqual(orientation.routeArguments(graph,incoming,args),{startDirections:['right'],endDirections:['bottom']});
  assert.deepEqual(orientation.routeArguments(graph,outgoing,args),{startDirections:['top'],endDirections:['left']});
  inputX=300;outputX=-200;
  assert.deepEqual(orientation.routeArguments(graph,incoming,args),{startDirections:['left'],endDirections:['bottom']});
  assert.deepEqual(orientation.routeArguments(graph,outgoing,args),{startDirections:['top'],endDirections:['right']});
  assert.deepEqual(args,{startDirections:['top'],endDirections:['bottom']});
  orientation.syncBoundarySymbols(graph,incoming);
  assert.match(attributes['symbol/d'], /L 0 39/);
  assert.equal(attributes['destination/refX'],85);
  inputX=-200;orientation.syncBoundarySymbols(graph,incoming);
  assert.match(attributes['symbol/d'], /L 160 39/);
  assert.equal(attributes['destination/refX'],75);
});
