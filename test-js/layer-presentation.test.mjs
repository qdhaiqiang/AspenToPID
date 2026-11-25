import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
const { apply, locked, cancelRefresh } = createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/layer-presentation.js');
test('view layer visibility and lock do not remove or mutate engineering data', () => {
  const cells = ['unit', 'stream', 'annotation'].map(kind => ({
    getData: () => ({ entityKind: kind }), isEdge: () => kind === 'stream',
    hide() { this.visible = false; }, show() { this.visible = true; }, removeTools() { this.toolsRemoved = true; }
  }));
  const settings = { equipment: { hidden: true }, streams: { locked: true } };
  apply({ getCells: () => cells }, settings);
  assert.equal(cells[0].visible, false);
  assert.equal(cells[1].visible, true);
  assert.equal(cells[1].toolsRemoved, true);
  assert.equal(locked(cells[2], settings), false);
  apply({ getCells: () => cells }, {});
  assert.equal(cells[0].visible, true);
});

test('设备图层恢复后等待端口重建，再刷新物流视图；取消待处理刷新', () => {
  const previousFrame = globalThis.requestAnimationFrame, previousCancel = globalThis.cancelAnimationFrame;
  const frames = new Map(); let sequence = 0, updates = 0, restored = 0;
  globalThis.requestAnimationFrame = fn => { const id = ++sequence; frames.set(id, fn); return id; };
  globalThis.cancelAnimationFrame = id => frames.delete(id);
  const unit = {visible:true, getData:()=>({entityKind:'unit'}), isVisible(){return this.visible;}, isEdge:()=>false,
    hide(){this.visible=false;}, show(){this.visible=true;}};
  const vertices = [{x:12,y:30}];
  const edge = {getData:()=>({entityKind:'stream'}), isVisible:()=>true, isEdge:()=>true, hide(){}, show(){}, getVertices:()=>vertices};
  const graph = {getCells:()=>[unit,edge], getEdges:()=>[edge], findViewByCell:()=>({update(){updates++;}}),
    trigger(name){if(name==='aspen:layer-restored')restored++;}};
  const frame = () => {const [id, fn] = frames.entries().next().value; frames.delete(id); fn();};
  try {
    apply(graph, {equipment:{hidden:true}}); assert.equal(frames.size, 0);
    apply(graph, {}); assert.equal(frames.size, 1);
    frame(); assert.equal(updates, 0); assert.equal(frames.size, 1);
    frame(); assert.equal(updates, 1); assert.equal(restored, 1); assert.deepEqual(edge.getVertices(), vertices);
    apply(graph, {equipment:{hidden:true}}); apply(graph, {}); assert.equal(frames.size, 1);
    apply(graph, {equipment:{hidden:true}}); assert.equal(frames.size, 0);
    apply(graph, {}); cancelRefresh(graph); assert.equal(frames.size, 0);
  } finally {
    globalThis.requestAnimationFrame = previousFrame; globalThis.cancelAnimationFrame = previousCancel;
  }
});
