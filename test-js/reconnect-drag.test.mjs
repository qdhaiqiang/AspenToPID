import test from 'node:test';
import assert from 'node:assert/strict';
import drag from '../src/cljs/aspen_to_pid/frontend/reconnect-drag.js';

test('port targeting uses screen distance and refuses ambiguous overlaps', () => {
  const ports = [{ id: 'a', x: 10, y: 10 }, { id: 'b', x: 30, y: 10 }];
  assert.equal(drag.nearestPort(ports, 11, 10)?.id, 'a');
  assert.equal(drag.nearestPort(ports, 20, 10), null);
  assert.equal(drag.nearestPort(ports, 100, 100), null);
  assert.equal(drag.nearestPort([{ id: 'bad', x: NaN, y: 0 }], 0, 0), null);
});

test('escape and release outside canvas cancel a drag without dropping', () => {
  const saved = { document: globalThis.document, window: globalThis.window,
    ResizeObserver: globalThis.ResizeObserver, requestAnimationFrame: globalThis.requestAnimationFrame,
    cancelAnimationFrame: globalThis.cancelAnimationFrame };
  const listeners = new Map();
  const element = () => ({ style: {}, dataset: {}, children: [], classList: { add() {}, remove() {} },
    setAttribute() {}, appendChild(child) { this.children.push(child); }, remove() {},
    addEventListener(type, callback) { this[type] = callback; },
    get firstChild() { return { setAttribute() {} }; } });
  const container = element();
  container.getBoundingClientRect = () => ({ left: 0, top: 0, right: 100, bottom: 100 });
  container.querySelectorAll = () => [];
  const calls = [];
  try {
    globalThis.document = { createElement: element, createElementNS: element };
    globalThis.window = { addEventListener(type, fn) { listeners.set(type, fn); },
      removeEventListener(type) { listeners.delete(type); } };
    globalThis.ResizeObserver = class { observe() {} disconnect() {} };
    globalThis.requestAnimationFrame = () => 1;
    globalThis.cancelAnimationFrame = () => {};
    const graph = { on() {}, off() {} };
    const control = drag.install(graph, container, { start: side => calls.push(side),
      cancel: () => calls.push('cancel'), drop: () => calls.push('drop') });
    control.update('stream:test', true);
    const handle = container.children[0].children[1];
    const start = () => handle.pointerdown({ button: 0, pointerId: 1, clientX: 20, clientY: 20,
      preventDefault() {}, stopPropagation() {} });
    start();
    listeners.get('keydown')({ key: 'Escape', preventDefault() {}, stopPropagation() {} });
    start();
    listeners.get('pointerup')({ pointerId: 1, clientX: 110, clientY: 50 });
    assert.deepEqual(calls, ['from', 'cancel', 'from', 'cancel']);
    assert.equal(listeners.has('pointerup'), false);
    control.dispose();
  } finally {
    Object.assign(globalThis, saved);
  }
});
