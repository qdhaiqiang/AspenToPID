import test from 'node:test';
import assert from 'node:assert/strict';
import portExit from '../src/cljs/aspen_to_pid/frontend/port-exit-router.js';

test('相向端口上的两条独立自动管线分开转弯，手工折点保持原值', () => {
  function unit(id, x, y, height, ports) {
    const box = {x, y, width:144, height};
    return {id, getBBox: () => box, getData: () => ({entityKind:'unit', portPositions:ports})};
  }
  function stream(id, source, sourcePort, target, targetPort) {
    return {id, getSource: () => ({cell:source.id, port:sourcePort}), getTarget: () => ({cell:target.id, port:targetPort}),
      getData: () => ({entityKind:'stream'})};
  }
  const tower = unit('tower',0,350,470,[{id:'top',side:'top',x:72,y:0}]);
  const cooler = unit('cooler',0,50,200,[{id:'in',side:'top',x:72,y:0},{id:'out',side:'bottom',x:72,y:200}]);
  const drum = unit('drum',450,320,120,[{id:'in',side:'left',x:0,y:60}]);
  const vapor = stream('vapor',tower,'top',cooler,'in'), liquid = stream('liquid',cooler,'out',drum,'in');
  const nodes = {tower,cooler,drum};
  const graph = {getCellById:id=>nodes[id], getNeighbors:n=>n===cooler ? [tower,drum] : [cooler],
    getConnectedEdges:n=>[vapor,liquid].filter(e=>[e.getSource().cell,e.getTarget().cell].includes(n.id))};
  const route = (cell,vertices=[]) => portExit.route(points=>points,null,vertices,{}, {cell,graph});
  const [top] = route(vapor), [bottom] = route(liquid);
  assert.ok(top.y > bottom.y && top.y < 350 && bottom.y > 250);
  assert.ok(top.x < 0 && bottom.x > 144);
  const manual = [{x:125,y:235}];
  assert.equal(route(vapor,manual),manual);
  cooler.getBBox().x += 100;
  assert.deepEqual(route(vapor),[]);
});
import router from '../src/cljs/aspen_to_pid/frontend/adaptive-router.js';

test('自动走线依次缩小间距及加大网格，只有最终正交回退才标记提示', () => {
  let calls = [], forceFallback = true;
  const presets = {
    manhattan(vertices, options, view) {
      calls.push({ vertices, options, view, context: this });
      if (options.padding === 18 || forceFallback) return options.fallbackRouter.call(this, vertices, options, view);
      return ['retry-ok'];
    },
    orth(vertices, options, view) { calls.push({ vertices, options, view, context: this, orth: true }); return ['orth']; }
  };
  const drawing = { edges: [{ router: { name: 'manhattan', args: { padding: 18, startDirections: ['right'], previousDirectionAngle: 90 } } }] };
  assert.equal(router.installAdaptiveFallback(drawing, presets), drawing);
  const context = {}, notices = [], view = {cell:{id:'s'},graph:{trigger(...args){notices.push(args)}}};
  assert.deepEqual(drawing.edges[0].router.call(context, [], {}, view), ['orth']);
  assert.equal(calls[1].options.padding, 5);
  assert.equal(calls[1].options.previousDirectionAngle, undefined);
  assert.deepEqual(calls[1].options.startDirections, ['right']);
  assert.equal(calls[2].options.step, 20);
  assert.equal(calls[3].options.step, 30);
  assert.deepEqual(calls[2].options.startDirections, ['right']);
  assert.deepEqual(calls[3].options.startDirections, ['right']);
  assert.equal(calls[4].orth, true);
  assert.equal(calls[4].context, context);
  assert.equal(view.__aspenRouteFallback, true);
  assert.equal(notices.length, 1);
  calls = []; forceFallback = false;
  assert.deepEqual(drawing.edges[0].router.call(context, [], {}, view), ['retry-ok']);
  assert.equal(view.__aspenRouteFallback, false);
  assert.equal(notices.length, 2);
});

test('粗网格找到路线时保持端口约束并清除回退标记', () => {
  const calls=[];
  const presets={manhattan(vertices,options,view){calls.push(options);return options.step===20?['coarse-ok']:options.fallbackRouter.call(this,vertices,options,view)},
    orth(){throw Error('成功后不应退回正交走线')}};
  const edge={router:{name:'manhattan',args:{maxLoopCount:15000,startDirections:['top'],endDirections:['left']}}};
  router.installAdaptiveFallback({edges:[edge]},presets);
  const view={};assert.deepEqual(edge.router([],{},view),['coarse-ok']);
  assert.equal(view.__aspenRouteFallback,false);assert.equal(calls.length,3);
  assert.deepEqual(calls[2].startDirections,['top']);assert.deepEqual(calls[2].endDirections,['left']);
  assert.equal(calls[2].maxLoopCount,15000);
});

test('手工折点失败时保留折点并提示；其他路由不修改', () => {
  let captured;
  const presets = { manhattan(vertices, options, view) { return options.fallbackRouter.call(this, vertices, options, view); },
    orth(vertices, options, view) { captured = { vertices, options, view }; return vertices; } };
  const other = { router: { name: 'normal' } };
  const edge = { router: { name: 'manhattan', args: {} } };
  router.installAdaptiveFallback({ edges: [edge, other] }, presets);
  const vertices = [{ x: 10, y: 20 }], view = {};
  assert.equal(edge.router(vertices, {}, view), vertices);
  assert.equal(captured.vertices, vertices);
  assert.equal(captured.view, view);
  assert.equal(view.__aspenRouteFallback, true);
  assert.deepEqual(other, { router: { name: 'normal' } });
});

test('手工折点仅在原顺序坐标保留时接受粗网格重试', () => {
  const vertices=[{x:10.25,y:20.35},{x:30,y:20}],calls=[];
  const route=[{x:0,y:20.4},{x:10.3,y:20.4},{x:30,y:20},{x:40,y:20}];
  const presets={manhattan(points,options,view){calls.push(options);return options.step===20?route:options.fallbackRouter.call(this,points,options,view)},
    orth(){throw Error('已保留折点时不应回退')}};
  const edge={router:{name:'manhattan',args:{startDirections:['right'],endDirections:['left']}}};router.installAdaptiveFallback({edges:[edge]},presets);
  const view={};assert.equal(edge.router(vertices,{},view),route);assert.equal(view.__aspenRouteFallback,false);
  assert.equal(calls[1].step,20);assert.equal(calls[1].snapToGrid,false);
  assert.deepEqual(calls[1].startDirections,['right']);assert.deepEqual(calls[1].endDirections,['left']);
  assert.deepEqual(vertices,[{x:10.25,y:20.35},{x:30,y:20}]);
  assert.equal(router.preservesWaypoints(route,vertices),true);
  assert.equal(router.preservesWaypoints(route,[vertices[1],vertices[0]]),false);
});

test('粗网格丢失手工折点时继续回退并保留原始坐标', () => {
  const vertices=[{x:10,y:20}],steps=[];let fallbackPoints;
  const presets={manhattan(points,options,view){steps.push(options.step);return options.step?[{x:10,y:30}]:options.fallbackRouter.call(this,points,options,view)},
    orth(points){fallbackPoints=points;return points}};
  const edge={router:{name:'manhattan',args:{}}};router.installAdaptiveFallback({edges:[edge]},presets);
  const view={};assert.equal(edge.router(vertices,{},view),vertices);assert.equal(fallbackPoints,vertices);
  assert.equal(view.__aspenRouteFallback,true);assert.deepEqual(steps,[undefined,20,30]);
});

test('设备移动后刷新物流视图，保留用户折点，跳过其他对象和未挂载视图', () => {
  const vertices = [{x:10,y:20}], calls = [];
  const first = {getData:()=>({entityKind:'stream'}), getVertices:()=>vertices};
  const missing = {getData:()=>({entityKind:'stream'})};
  const annotation = {getData:()=>({entityKind:'annotation'})};
  const graph = {getEdges:()=>[first,missing,annotation], findViewByCell(edge) {
    calls.push(['find',edge]);
    return edge === first ? {update() { calls.push(['update',edge]); }} : null;
  }};
  router.refreshAfterNodeMove(graph);
  assert.deepEqual(calls, [['find',first],['update',first],['find',missing]]);
  assert.deepEqual(first.getVertices(), [{x:10,y:20}]);
});

test('首次曼哈顿走线禁止吸附人工折点，仍需核验实际路线', () => {
  const vertices=[{x:13.25,y:27.35}],calls=[];
  const presets={manhattan(points,options){calls.push(options);return options.step===20?[{x:13.3,y:27.4}]:[{x:10,y:30}]},
    orth(){throw Error('粗网格保留折点后不应回退')}};
  const edge={router:{name:'manhattan',args:{startDirections:['right']}}};router.installAdaptiveFallback({edges:[edge]},presets);
  const view={},route=edge.router(vertices,{},view);
  assert.equal(calls[0].snapToGrid,false);assert.equal(calls[1].step,20);assert.equal(calls[1].snapToGrid,false);
  assert.equal(router.preservesWaypoints(route,vertices),true);assert.equal(view.__aspenRouteFallback,false);
});

test('首次及重试都未保留人工折点时显式回退并提示', () => {
  const vertices=[{x:13.25,y:27.35}],calls=[];
  const presets={manhattan(points,options){calls.push(options);return [{x:10,y:30}]},orth(points){return points}};
  const edge={router:{name:'manhattan',args:{}}};router.installAdaptiveFallback({edges:[edge]},presets);
  const view={},route=edge.router(vertices,{},view);
  assert.deepEqual(route,vertices);assert.equal(view.__aspenRouteFallback,true);assert.equal(calls.length,3);
});
