import test from 'node:test';
import assert from 'node:assert/strict';
import controls from '../src/cljs/aspen_to_pid/frontend/viewport-controls.js';

test('平移限制保证图形至少部分留在画布内', () => {
  const {clampTranslation} = controls;
  assert.equal(clampTranslation(-10000, 100, 500, 1, 600), -520);
  assert.equal(clampTranslation(10000, 100, 500, 1, 600), 420);
  assert.equal(clampTranslation(0, 100, 500, 1, 600), 0);
  assert.equal(clampTranslation(42, 0, 0, 1, 600), 42);
});

test('中键平移、双击适应及销毁均不拦截左键', () => {
  const listeners = () => {
    const callbacks = new Map();
    return {addEventListener:(type,cb)=>callbacks.set(type,cb), removeEventListener:(type)=>callbacks.delete(type),
      fire:(type,event)=>callbacks.get(type)?.({...event,type,preventDefault(){this.prevented=true},stopPropagation(){this.stopped=true}}), callbacks};
  };
  const previous = globalThis.window, win = listeners(), container = Object.assign(listeners(), {
    clientWidth:600,clientHeight:400,classList:{add(){},remove(){}}
  });
  globalThis.window = win;
  try {
    let translation={tx:0,ty:0},fits=0;
    const graph={getContentArea:()=>({x:100,y:100,width:500,height:300}),scale:()=>({sx:1,sy:1}),
      translate:(x,y)=>x===undefined?translation:(translation={tx:x,ty:y}),zoomToFit:()=>fits++};
    const dispose=controls.install(graph,container,{});
    container.fire('pointerdown',{button:0,pointerId:1,clientX:10,clientY:10});
    assert.equal(win.callbacks.size,0);
    container.fire('pointerdown',{button:1,pointerId:2,clientX:10,clientY:10});
    win.fire('pointermove',{pointerId:2,buttons:4,clientX:10000,clientY:10000});
    assert.deepEqual(translation,{tx:420,ty:220});
    win.fire('pointerup',{pointerId:2,clientX:10000,clientY:10000});
    container.fire('pointerdown',{button:1,pointerId:3,clientX:10,clientY:10});
    win.fire('pointerup',{pointerId:3,clientX:10,clientY:10});
    container.fire('pointerdown',{button:1,pointerId:4,clientX:10,clientY:10});
    assert.equal(fits,1);
    dispose();assert.equal(container.callbacks.size,0);assert.equal(win.callbacks.size,0);
  } finally {globalThis.window=previous;}
});

test('中键平移时失焦或窗口外释放会结束拖动，不会继续改变视图', () => {
  const listeners = () => {
    const callbacks = new Map();
    return {addEventListener:(type,cb)=>callbacks.set(type,cb), removeEventListener:(type)=>callbacks.delete(type),
      fire:(type,event={})=>callbacks.get(type)?.({...event,type,preventDefault(){},stopPropagation(){}}), callbacks};
  };
  const previous = globalThis.window, win = listeners(), classes = new Set();
  const container = Object.assign(listeners(), {clientWidth:600,clientHeight:400,
    classList:{add:name=>classes.add(name),remove:name=>classes.delete(name)}});
  globalThis.window = win;
  try {
    let translation={tx:0,ty:0};
    const graph={getContentArea:()=>({x:100,y:100,width:500,height:300}),scale:()=>({sx:1,sy:1}),
      translate:(x,y)=>x===undefined?translation:(translation={tx:x,ty:y}),zoomToFit:()=>{}};
    const dispose=controls.install(graph,container,{});
    container.fire('pointerdown',{button:1,pointerId:1,clientX:10,clientY:10});
    win.fire('blur');
    assert.equal(classes.size,0); assert.equal(win.callbacks.size,0);
    win.fire('pointermove',{pointerId:1,buttons:4,clientX:100,clientY:100});
    assert.deepEqual(translation,{tx:0,ty:0});
    container.fire('pointerdown',{button:1,pointerId:2,clientX:10,clientY:10});
    win.fire('pointermove',{pointerId:2,buttons:0,clientX:100,clientY:100});
    assert.equal(classes.size,0); assert.equal(win.callbacks.size,0);
    assert.deepEqual(translation,{tx:0,ty:0});
    container.fire('pointerdown',{button:1,pointerId:3,clientX:10,clientY:10});
    win.fire('pointermove',{pointerId:3,buttons:4,clientX:20,clientY:20});
    assert.deepEqual(translation,{tx:10,ty:10});
    dispose(); assert.equal(win.callbacks.size,0);
  } finally {globalThis.window=previous;}
});
