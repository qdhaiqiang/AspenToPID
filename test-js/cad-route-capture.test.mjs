import {test} from 'node:test';
import assert from 'node:assert/strict';
import captureModule from '../src/cljs/aspen_to_pid/frontend/cad-route-capture.js';

test('captures actual rendered paths and control centers, excluding rejected items', () => {
  const paths = {'stream:S': 'M 1 2 L 3 4', 'pfd-lead:I': 'M 2 3 L 4 5', 'pfd-signal:C': 'M 4 5 L 7 8'};
  const nodes = {'pfd-control:I': {getPosition: () => ({x: 2, y: 4}), getSize: () => ({width: 4, height: 6})},
                 'pfd-control:V': {getPosition: () => ({x: 6, y: 8}), getSize: () => ({width: 2, height: 2})}};
  const graph = {getCellById: id => nodes[id] || (paths[id] && {id}),
    findViewByCell: cell => ({sourcePoint: {x: 1, y: 2}, routePoints: [], targetPoint: {x: 3, y: 4},
      container: {querySelector: () => ({getAttribute: () => paths[cell.id]})}})};
  const snapshot = {case: {streams: [{id: 'S'}]}, pid: {items: [
    {id: 'I', kind: 'instrument', pfd_anchor: {}, status: 'proposed'},
    {id: 'V', kind: 'valve', pfd_anchor: {}, status: 'proposed'},
    {id: 'R', kind: 'valve', pfd_anchor: {}, status: 'rejected'}],
    signals: [{id: 'C', source_id: 'I', target_id: 'V', state: 'draft'}]}};
  assert.deepEqual(captureModule.capture(graph, snapshot), {version: 2, plot_format: 1, streams: {S: paths['stream:S']},
    anchor_routes: {S: [{x: 1, y: 2}, {x: 3, y: 4}]},
    controls: {I: {x: 4, y: 7}, V: {x: 7, y: 9}}, leads: {I: paths['pfd-lead:I']}, signals: {C: paths['pfd-signal:C']}});
  delete paths['stream:S'];
  assert.throws(() => captureModule.capture(graph, snapshot), /路线尚未完成或被隐藏/);
});

test('captures PID object positions and rendered signals without importing annotations as topology', () => {
  const nodes = [{id: 'unit:1', getData: () => ({entityKind: 'unit'}), getPosition: () => ({x: 20, y: 30})},
    {id: 'pid:v1', getData: () => ({entityKind: 'pid-item'}), getPosition: () => ({x: 50, y: 60})},
    {id: 'note', getData: () => ({entityKind: 'annotation-text'})}];
  const edges = [{id: 'stream:S', getData: () => ({entityKind: 'stream'})},
    {id: 'signal:X', getData: () => ({entityKind: 'pid-signal'})}];
  const graph = {getNodes: () => nodes, getEdges: () => edges,
    findViewByCell: edge => ({container: {querySelector: () => ({getAttribute: () => edge.id === 'stream:S' ? 'M 0 0 L 5 0' : 'M 2 2 L 3 3'})}})};
  assert.deepEqual(captureModule.capturePid(graph), {version: 3, plot_format: 2, kind: 'pid',
    nodes: {'unit:1': {x: 20, y: 30}, 'pid:v1': {x: 50, y: 60}},
    edges: {'stream:S': 'M 0 0 L 5 0', 'signal:X': 'M 2 2 L 3 3'}});
});

test('P&ID 管线锚点随实际线路一起采集，缺失路线时拒绝导出', () => {
  const nodes=[{id:'unit:1',getData:()=>({entityKind:'unit'}),getPosition:()=>({x:0,y:0})},
    {id:'pid:v',getData:()=>({entityKind:'pid-item',inlineAnchor:true,streamId:'S'}),getPosition:()=>({x:2,y:3})}];
  const stream={id:'stream:S',getData:()=>({entityKind:'stream'})};
  const graph={getNodes:()=>nodes,getEdges:()=>[stream],getCellById:id=>id==='stream:S'?stream:null,
    findViewByCell:()=>({sourcePoint:{x:0,y:0},routePoints:[{x:5,y:0}],targetPoint:{x:5,y:5},
      container:{querySelector:()=>({getAttribute:()=> 'M 0 0 L 5 0 L 5 5'})}})};
  assert.deepEqual(captureModule.capturePid(graph).anchor_routes.S,[{x:0,y:0},{x:5,y:0},{x:5,y:5}]);
  graph.getCellById=()=>null;
  assert.throws(()=>captureModule.capturePid(graph),/锚点尚未完成/);
});

test('P&ID 采集实际文字、编号框和引线，保留无边框背景样式', () => {
  const previousPoint=globalThis.DOMPoint, previousStyle=globalThis.getComputedStyle;
  const matrix={a:1,b:0,c:0,d:1,e:10,f:20};
  const inverse={multiply:()=>matrix};
  globalThis.DOMPoint=class {constructor(x,y){this.x=x;this.y=y} matrixTransform(m){return {x:this.x+m.e,y:this.y+m.f}}};
  globalThis.getComputedStyle=()=>({fill:'#fff',stroke:'none'});
  try {
    const box={getBBox:()=>({x:1,y:2,width:30,height:10}),getCTM:()=>matrix};
    const span={...box,textContent:'S-101'};
    const text={tagName:'text',querySelectorAll:()=>[span]};
    const rect={...box,tagName:'rect'};
    const line={tagName:'line',getCTM:()=>matrix,getAttribute:k=>({x1:'0',y1:'0',x2:'5',y2:'6'}[k])};
    const group={querySelectorAll:()=>[rect,text,line]};
    const container={querySelectorAll:()=>[group]},viewport={getCTM:()=>({inverse:()=>inverse})};
    assert.deepEqual(captureModule.captureEdgeLabels(container,viewport,'stream:S'),[
      {kind:'rect',x:11,y:22,w:30,h:10,fill:true,stroke:false},
      {kind:'text',text:'S-101',x:11,y:22,w:30,h:10},
      {kind:'line',x1:10,y1:20,x2:15,y2:26}]);
  } finally {globalThis.DOMPoint=previousPoint;globalThis.getComputedStyle=previousStyle;}
});
