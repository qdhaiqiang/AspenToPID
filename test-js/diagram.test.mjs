import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import diagram from '../src/cljs/aspen_to_pid/frontend/diagram.js';

const data = JSON.parse(await readFile('fixtures/synthetic/fine-methanol-water.json', 'utf8'));
const symbols = [
  { id: 'tower', kind: 'distillation-column', shape: 'rect', color: '#e0ecfa' },
  { id: 'heat', kind: 'heat-exchanger', shape: 'ellipse', color: '#eeeeee' },
  { id: 'pump', kind: 'pump', shape: 'ellipse', color: '#f0f8ff' }
];
const mapping = { 'distillation-column': 'tower', 'heat-exchanger': 'heat', pump: 'pump' };

test('按 JSON 的每个单元、边界和端口建立拓扑', () => {
  const topology = diagram.buildTopology(data);
  assert.equal(topology.children.length, 6);
  assert.equal(topology.edges.length, data.streams.length);
  assert.deepEqual(topology.edges.find(e => e.id === 'stream:distillate').sources, ['port:column-01:top']);
  assert.deepEqual(topology.edges.find(e => e.id === 'stream:distillate').targets, ['port:exchanger-01:in']);
  assert.notDeepEqual(topology.edges.find(e => e.id === 'stream:bottoms').sources, topology.edges.find(e => e.id === 'stream:distillate').sources);
});

test('生成的可编辑图包含映射图例、物流名称及独立连接', async () => {
  const result = await diagram.layoutDiagram(data, symbols, mapping);
  assert.equal(result.nodes.length, 6);
  assert.equal(result.edges.length, 5);
  assert.equal(result.nodes.find(n => n.id === 'unit:exchanger-01').shape, 'ellipse');
  const edge = result.edges.find(e => e.id === 'stream:cooled');
  assert.equal(edge.source.port, 'port:exchanger-01:out');
  assert.equal(edge.target.port, 'port:pump-01:in');
  assert.equal(edge.labels[0].attrs.label.text, '换热后物流');
});

test('同类型设备可独立选择图例，丢失绑定不得静默回退', async () => {
  const model = structuredClone(data);
  const original = model.units.find(unit => unit.id === 'exchanger-01');
  model.units.push({...structuredClone(original), id:'exchanger-02'});
  const library = [...symbols, {id:'heat-alt', kind:'heat-exchanger', shape:'rect', color:'#ffffff'}];
  model.drawing_rules = {unit_symbols:{'exchanger-01':{symbol_id:'heat-alt', source_reference:'用户选择'}}};
  const graph = await diagram.layoutDiagram(model, library, mapping);
  assert.equal(graph.nodes.find(node => node.id === 'unit:exchanger-01').data.symbolId, 'heat-alt');
  assert.equal(graph.nodes.find(node => node.id === 'unit:exchanger-02').data.symbolId, 'heat');
  model.drawing_rules.unit_symbols['exchanger-01'].symbol_id = 'missing';
  const missing = await diagram.layoutDiagram(model, library, mapping);
  assert.equal(missing.nodes.find(node => node.id === 'unit:exchanger-01').data.missingSymbol, true);
  assert.equal(missing.nodes.find(node => node.id === 'unit:exchanger-02').data.symbolId, 'heat');
});

test('带底部端口的通用设备名称保持居中，长标签缩小以减少溢出', async () => {
  const model=structuredClone(data),unit=model.units[0];
  unit.tag='PRODUCT-MANIFOLD';unit.name='三产品批次切换歧管';
  unit.ports.push({id:'bottom-extra',direction:'out',side:'bottom'});
  const graph=await diagram.layoutDiagram(model,symbols,mapping),node=graph.nodes.find(n=>n.id===`unit:${unit.id}`);
  assert.equal(node.attrs.label.refX,'50%');assert.ok(node.attrs.label.fontSize>=10&&node.attrs.label.fontSize<14);
  assert.equal(node.label,`${unit.tag}\n${unit.name}`);
  assert.equal(node.data.portPositions.find(p=>p.id===`port:${unit.id}:bottom-extra`).side,'bottom');
  assert.deepEqual(model.streams,data.streams);
});

test('缺少图例时绘制虚线占位符，不能画成其他设备', async () => {
  const graph = await diagram.layoutDiagram(data, symbols, { ...mapping, pump: 'missing' });
  const node = graph.nodes.find(n => n.id === 'unit:pump-01');
  assert.equal(node.data.missingSymbol, true);
  assert.equal(node.shape, 'rect');
  assert.equal(node.attrs.body.strokeDasharray, '5 3');
  assert.equal(node.attrs.missingNote.text, '图例待补充');
  assert.equal(node.label.includes('图例待补充'), false);
  const placed = graph.nodes.find(n => n.data.unitType === 'pump' && !n.data.missingSymbol);
  assert.equal(placed, undefined);
});

test('自定义路径以受限 SVG path 输出，非法路径被拒绝', async () => {
  const custom = symbols.map(s => s.id === 'tower' ? { ...s, shape: 'path', path: 'M 10 37 L 134 37' } : s);
  const graph = await diagram.layoutDiagram(data, custom, mapping);
  assert.equal(graph.nodes.find(n => n.id === 'unit:column-01').attrs.symbol.d, 'M 10 37 L 134 37');
  custom[0].path = '<script>alert(1)</script>';
  await assert.rejects(() => diagram.layoutDiagram(data, custom, mapping), /路径无效/);
});

test('保留用户调整的节点位置和物流折点', async () => {
  const graph = await diagram.layoutDiagram(data, symbols, mapping,
    { 'unit:pump-01': { x: 20, y: 40 } }, { 'stream:cooled': [{ x: 50, y: 60 }] });
  assert.equal(graph.nodes.find(n => n.id === 'unit:pump-01').x, 20);
  assert.deepEqual(graph.edges.find(e => e.id === 'stream:cooled').vertices, [{ x: 50, y: 60 }]);
});

test('明确汽化返回的再沸器默认放在塔下方，已保存位置不变', async () => {
  const model=JSON.parse(await readFile('fixtures/synthetic/methanol-water-30-99-simulation.json','utf8'));
  const library=[...symbols,{id:'vessel',kind:'vessel',shape:'rect',color:'#ffffff'}];
  const map={...mapping,vessel:'vessel'};
  const graph=await diagram.layoutDiagram(model,library,map);
  const column=graph.nodes.find(n=>n.id==='unit:column-01'),reboiler=graph.nodes.find(n=>n.id==='unit:reboiler-01');
  assert.ok(reboiler.y>=column.y+column.height);
  const cooler=graph.nodes.find(n=>n.id==='unit:bottom-cooler-01');
  assert.equal(cooler.y,reboiler.y);
  assert.ok(cooler.x>reboiler.x+reboiler.width);
  const outlet=graph.nodes.find(n=>n.id==='boundary:out:bottoms-export');
  assert.equal(outlet.y+outlet.height/2,cooler.y+cooler.height/2);
  const fixed=await diagram.layoutDiagram(model,library,map,{'unit:reboiler-01':{x:20,y:40},'unit:bottom-cooler-01':{x:500,y:20}});
  assert.deepEqual(((n)=>({x:n.x,y:n.y}))(fixed.nodes.find(n=>n.id==='unit:reboiler-01')),{x:20,y:40});
  assert.deepEqual(((n)=>({x:n.x,y:n.y}))(fixed.nodes.find(n=>n.id==='unit:bottom-cooler-01')),{x:500,y:20});
  const coolerFixed=await diagram.layoutDiagram(model,library,map,{'unit:bottom-cooler-01':{x:500,y:20}});
  assert.deepEqual(((n)=>({x:n.x,y:n.y}))(coolerFixed.nodes.find(n=>n.id==='unit:bottom-cooler-01')),{x:500,y:20});
  const routed=await diagram.layoutDiagram(model,library,map,{}, {'stream:boilup':[{x:50,y:60}]});
  assert.deepEqual(routed.edges.find(e=>e.id==='stream:boilup').vertices,[{x:50,y:60}]);
});

test('经审核导入的 CAD 折点使用直连路由，普通折点仍保留自动路由', async () => {
  const model = structuredClone(data);
  const id = model.streams[0].id;
  model.drawing_rules = {...model.drawing_rules, cad_route_streams: [id]};
  const vertices = [{x: 200, y: 240}, {x: 300, y: 240}];
  const graph = await diagram.layoutDiagram(model, symbols, mapping, {}, {[`stream:${id}`]: vertices});
  const edge = graph.edges.find(e => e.id === `stream:${id}`);
  assert.equal(edge.router.name, 'normal');
  assert.deepEqual(edge.vertices, vertices);
  const auto = await diagram.layoutDiagram(model, symbols, mapping);
  assert.equal(auto.edges.find(e => e.id === `stream:${id}`).router.name, 'manhattan');
});

test('跨线样式按结构化规则选择，兼容历史参考图', async () => {
  const book = JSON.parse(await readFile('fixtures/project/t101-reference-book.json', 'utf8'));
  const s = book.book.sheets[0].snapshot;
  const reference = await diagram.layoutDiagram(s.case, s.symbols, s.mapping, s.positions, s.routes, s.label_offsets);
  assert.ok(reference.edges.every(edge => edge.connector.args.type === 'gap'));
  assert.deepEqual(reference.edges.map(e => [e.id, e.source, e.target]),
    s.case.streams.map(stream => [
      `stream:${stream.id}`,
      stream.from ? {cell:`unit:${stream.from.unit_id}`,port:`port:${stream.from.unit_id}:${stream.from.port_id}`}
                  : {cell:`boundary:in:${stream.id}`},
      stream.to ? {cell:`unit:${stream.to.unit_id}`,port:`port:${stream.to.unit_id}:${stream.to.port_id}`}
                : {cell:`boundary:out:${stream.id}`}
    ]));
  const other = await diagram.layoutDiagram(data, symbols, mapping);
  assert.ok(other.edges.every(edge => edge.connector.args.type === undefined));
  const changed = structuredClone(s.case);
  changed.engineering_basis.layout_constraints = '';
  changed.provenance.source_reference = '人工登记的另一个来源';
  const stillGap = await diagram.layoutDiagram(changed, s.symbols, s.mapping, s.positions, s.routes, s.label_offsets);
  assert.ok(stillGap.edges.every(edge => edge.connector.args.type === 'gap'));
  changed.drawing_rules.crossing_style = 'jump';
  const explicitJump = await diagram.layoutDiagram(changed, s.symbols, s.mapping, s.positions, s.routes, s.label_offsets);
  assert.ok(explicitJump.edges.every(edge => edge.connector.args.type === undefined));
  const legacy = structuredClone(s.case); delete legacy.drawing_rules.crossing_style;
  const historical = await diagram.layoutDiagram(legacy, s.symbols, s.mapping, s.positions, s.routes, s.label_offsets);
  assert.ok(historical.edges.every(edge => edge.connector.args.type === 'gap'));
  legacy.drawing_rules.crossing_style = 'jump';
  const legacyOverride = await diagram.layoutDiagram(legacy, s.symbols, s.mapping, s.positions, s.routes, s.label_offsets);
  assert.ok(legacyOverride.edges.every(edge => edge.connector.args.type === undefined));
  const generalGap = structuredClone(data); generalGap.drawing_rules = {crossing_style:'gap'};
  const general = await diagram.layoutDiagram(generalGap, symbols, mapping);
  assert.ok(general.edges.every(edge => edge.connector.args.type === 'gap'));
});

test('固定图例定义在预置数据变化后仍保留原轮廓及端口引线', async () => {
  const shapes = [{ id: 'tower', kind: 'distillation-column', shape: 'pfd-column', color: '#e0ecfa' }, ...symbols.slice(1)];
  const snapshot = diagram.freezeSymbolGeometry('pfd-column');
  assert.equal(diagram.validGeometrySnapshot('pfd-column', snapshot), true);
  assert.equal(diagram.validGeometrySnapshot('pfd-pump', snapshot), false);
  const bad = structuredClone(snapshot); bad.definition.paths[0][0][0] = 9999;
  assert.equal(diagram.validGeometrySnapshot('pfd-column', bad), false);
  const fixed = shapes.map(s => s.id === 'tower' ? { ...s, geometry_snapshot: snapshot } : s);
  const preset = requireSymbolData()['pfd-column'];
  const original = preset.paths[0][0][0];
  try {
    requireSymbolData()['pfd-column'].paths[0][0][0] = original + 1;
    const old = await diagram.layoutDiagram(data, fixed, mapping);
    const dynamic = await diagram.layoutDiagram(data, shapes, mapping);
    const a = old.nodes.find(n => n.id === 'unit:column-01'), b = dynamic.nodes.find(n => n.id === 'unit:column-01');
    assert.equal(a.data.engineeringGeometry.paths[0][0][0], original);
    assert.match(a.attrs.symbol.d, new RegExp(`^M ${original} `));
    assert.match(b.attrs.symbol.d, new RegExp(`^M ${original + 1} `));
    assert.deepEqual(a.data.portPositions.map(p => p.id), data.units[0].ports.map(p => `port:column-01:${p.id}`));
    delete requireSymbolData()['pfd-column'];
    const withoutPreset = await diagram.layoutDiagram(data, fixed, mapping);
    assert.equal(withoutPreset.nodes.find(n => n.id === 'unit:column-01').data.engineeringGeometry.paths[0][0][0], original);
    await assert.rejects(() => diagram.layoutDiagram(data, shapes, mapping), /形状或颜色无效/);
  } finally {
    preset.paths[0][0][0] = original;
    requireSymbolData()['pfd-column'] = preset;
  }
});

test('连续精馏参考设备图形保留显式接口方位、位号和待定工况', async () => {
  const demo = JSON.parse(await readFile('fixtures/synthetic/continuous-methanol-water-demo.json', 'utf8'));
  const library = [
    { id: 'ct', kind: 'distillation-column', shape: 'pfd-column', color: '#ffffff' },
    { id: 'hx', kind: 'heat-exchanger', shape: 'pfd-exchanger', color: '#ffffff' },
    { id: 'pu', kind: 'pump', shape: 'pfd-pump', color: '#ffffff' },
    { id: 've', kind: 'vessel', shape: 'pfd-vessel', color: '#ffffff' }
  ];
  const result = await diagram.layoutDiagram(demo, library, {
    'distillation-column': 'ct', 'heat-exchanger': 'hx', pump: 'pu', vessel: 've'
  });
  const tower = result.nodes.find(n => n.id === 'unit:column-01');
  assert.equal(tower.attrs.tag.text, 'T-101');
  assert.ok(tower.attrs.symbol.d.includes('L'));
  assert.equal(tower.height, 200);
  assert.deepEqual(tower.data.portPositions.find(p => p.id === 'port:column-01:top').y, 0);
  assert.deepEqual(tower.data.portPositions.find(p => p.id === 'port:column-01:bottom').y, 200);
  const stream = result.edges.find(e => e.id === 'stream:overhead');
  assert.equal(stream.source.port, 'port:column-01:top');
  assert.equal(stream.labels[1].attrs.label.text, 'S-102');
  assert.equal(stream.labels[0].attrs.label.text, '塔顶气相\nF: 100 kg/h');
  assert.equal(result.edges.length, demo.streams.length);
});

test('新版精馏塔保持高细轮廓、明确端口与旧图例兼容', async () => {
  const demo = JSON.parse(await readFile('fixtures/synthetic/continuous-methanol-water-demo.json', 'utf8'));
  // 此用例专门验证旧版卧式换热器的左侧进口引线。
  Object.assign(demo.units.find(u => u.id === 'condenser-01').ports.find(p => p.id === 'in'), {side:'left',offset:0.5});
  const source = requireSymbolData();
  const tower = source['pfd-column-tall'];
  const points = tower.paths.flat();
  const spanX = Math.max(...points.map(p => p[0])) - Math.min(...points.map(p => p[0]));
  const spanY = Math.max(...points.map(p => p[1])) - Math.min(...points.map(p => p[1]));
  assert.ok(spanY / spanX > 6, '塔体高度应显著大于宽度');
  const shapes = [
    { id: 'ct', kind: 'distillation-column', shape: 'pfd-column-tall', color: '#ffffff' },
    { id: 'hx', kind: 'heat-exchanger', shape: 'pfd-exchanger', color: '#ffffff' },
    { id: 'pu', kind: 'pump', shape: 'pfd-pump', color: '#ffffff' },
    { id: 've', kind: 'vessel', shape: 'pfd-vessel', color: '#ffffff' }
  ];
  const mapping = { 'distillation-column': 'ct', 'heat-exchanger': 'hx', pump: 'pu', vessel: 've' };
  const graph = await diagram.layoutDiagram(demo, shapes, mapping, { 'unit:column-01': { x: 80, y: 100 } });
  const rendered = graph.nodes.find(n => n.id === 'unit:column-01');
  assert.deepEqual([rendered.x, rendered.y, rendered.height], [80, 100, 470]);
  assert.equal(rendered.data.portPositions.find(p => p.id === 'port:column-01:top').y, 0);
  assert.equal(rendered.data.portPositions.find(p => p.id === 'port:column-01:bottom').y, 470);
  assert.equal(graph.edges.length, demo.streams.length);
  const condenser = graph.nodes.find(n => n.id === 'unit:condenser-01');
  const inlet = condenser.data.portPositions.find(p => p.id === 'port:condenser-01:in');
  const shell = source['pfd-exchanger'].paths[0];
  const onShell = shell.slice(1).some((b, i) => {
    const a = shell[i], cross = (inlet.endX - a[0]) * (b[1] - a[1]) - (inlet.endY - a[1]) * (b[0] - a[0]);
    return Math.abs(cross) < 1e-5 && inlet.endY >= Math.min(a[1], b[1]) - 1e-6 && inlet.endY <= Math.max(a[1], b[1]) + 1e-6;
  });
  assert.ok(onShell && inlet.endX < 30, '换热器进口引线应止于外壳左侧，而非延伸到筒体内');
  assert.deepEqual(graph.edges.find(e => e.id === 'stream:overhead').router.args.startDirections, ['top']);
  assert.deepEqual(graph.edges.find(e => e.id === 'stream:reflux').router.args.endDirections, ['right']);
  shapes[0].shape = 'pfd-column';
  const legacy = await diagram.layoutDiagram(demo, shapes, mapping);
  assert.equal(legacy.nodes.find(n => n.id === 'unit:column-01').height, 200);
});

test('通用图例同样遵循显式端口方位，默认案例布局不覆盖已保存位置', async () => {
  const changed = structuredClone(data);
  changed.units[0].ports[0].side = 'top';
  changed.units[0].ports[0].offset = 0.25;
  const graph = await diagram.layoutDiagram(changed, symbols, mapping);
  const port = graph.nodes.find(n => n.id === 'unit:column-01').data.portPositions[0];
  assert.deepEqual([port.side, port.x, port.y], ['top', 36, 0]);
  const demo = JSON.parse(await readFile('fixtures/synthetic/continuous-methanol-water-demo.json', 'utf8'));
  const library = [
    { id: 'ct', kind: 'distillation-column', shape: 'pfd-column-tall', color: '#ffffff' },
    { id: 'hx', kind: 'heat-exchanger', shape: 'pfd-exchanger', color: '#ffffff' },
    { id: 'pu', kind: 'pump', shape: 'pfd-pump', color: '#ffffff' },
    { id: 've', kind: 'vessel', shape: 'pfd-vessel', color: '#ffffff' }
  ];
  const result = await diagram.layoutDiagram(demo, library,
    { 'distillation-column': 'ct', 'heat-exchanger': 'hx', pump: 'pu', vessel: 've' },
    { 'unit:column-01': { x: 21, y: 42 } });
  assert.equal(result.nodes.find(n => n.id === 'unit:column-01').x, 21);
  assert.equal(result.nodes.find(n => n.id === 'unit:condenser-01').x, 720);
});

test('参考塔体外形保留明确端口，内部不再标注待定', async () => {
  const demo = JSON.parse(await readFile('fixtures/synthetic/continuous-methanol-water-demo.json', 'utf8'));
  const shape = requireSymbolData()['pfd-column-profile'];
  assert.equal(shape.paths.length, 1, '不添加未经确认的塔板、填料或其他内部线条');
  assert.equal(shape.internalLabel, '内件\n待定');
  const library = [
    { id: 'ct', kind: 'distillation-column', shape: 'pfd-column-profile', color: '#ffffff' },
    { id: 'hx', kind: 'heat-exchanger', shape: 'pfd-exchanger', color: '#ffffff' },
    { id: 'pu', kind: 'pump', shape: 'pfd-pump', color: '#ffffff' },
    { id: 've', kind: 'vessel', shape: 'pfd-vessel', color: '#ffffff' }
  ];
  const graph = await diagram.layoutDiagram(demo, library,
    { 'distillation-column':'ct', 'heat-exchanger':'hx', pump:'pu', vessel:'ve' });
  const tower = graph.nodes.find(n => n.id === 'unit:column-01');
  assert.equal(tower.attrs.internalNote, undefined, '内件说明不渲染到图面');
  assert.equal(tower.attrs.tag.text, 'T-101');
  const ports = new Map(tower.data.portPositions.map(p => [p.id.split(':').pop(), p]));
  assert.deepEqual([ports.get('top').endX, ports.get('top').endY], [72,35]);
  assert.deepEqual([ports.get('bottom').endX, ports.get('bottom').endY], [72,442]);
  assert.deepEqual([ports.get('feed').endX, ports.get('feed').endY], [40,235]);
  assert.equal(graph.edges.find(e=>e.id==='stream:overhead').source.port, 'port:column-01:top');
  assert.equal(graph.edges.find(e=>e.id==='stream:reflux').target.port, 'port:column-01:reflux');
  assert.equal(graph.edges.find(e=>e.id==='stream:boilup').target.port, 'port:column-01:boilup');
  assert.equal(graph.edges.find(e=>e.id==='stream:bottom-draw').source.port, 'port:column-01:bottom');
});

test('参考设备采用内置客户图例符号，符号细节不影响端口吸附外壳且九条物流端点不变', async () => {
  const demo = JSON.parse(await readFile('fixtures/synthetic/continuous-methanol-water-demo.json', 'utf8'));
  const symbolData = requireSymbolData();
  const library = [
    {id:'tower',kind:'distillation-column',shape:'pfd-column-profile',color:'#ffffff'},
    {id:'hx',kind:'heat-exchanger',shape:'pfd-exchanger-vertical',color:'#ffffff'},
    {id:'vessel',kind:'vessel',shape:'pfd-vessel-horizontal',color:'#ffffff'},
    {id:'pump',kind:'pump',shape:'pfd-pump-generic',color:'#ffffff'}
  ];
  const mapping={'distillation-column':'tower','heat-exchanger':'hx',vessel:'vessel',pump:'pump'};
  const graph=await diagram.layoutDiagram(demo,library,mapping);
  for (const shape of ['pfd-exchanger-vertical','pfd-vessel-horizontal','pfd-pump-generic']) {
    assert.ok(symbolData[shape].paths.length>=1,`${shape} 至少包含外壳轮廓`);
    assert.ok(symbolData[shape].paths[0].length>=3,`${shape} 的首条路径须为闭合外壳，供端口吸附`);
  }
  for (const node of graph.nodes.filter(n=>n.data.entityKind==='unit')) {
    const shell=symbolData[node.data.engineeringShape].paths[0];
    for(const port of node.data.portPositions) {
      const onShell=shell.slice(1).some((b,i)=>{
        const a=shell[i], cross=(port.endX-a[0])*(b[1]-a[1])-(port.endY-a[1])*(b[0]-a[0]);
        return Math.abs(cross)<1e-5 && port.endX>=Math.min(a[0],b[0])-1e-6 && port.endX<=Math.max(a[0],b[0])+1e-6 && port.endY>=Math.min(a[1],b[1])-1e-6 && port.endY<=Math.max(a[1],b[1])+1e-6;
      });
      assert.ok(onShell,`${port.id} 的引线应到达外壳`);
    }
  }
  for (const stream of demo.streams) {
    const edge=graph.edges.find(e=>e.id===`stream:${stream.id}`);
    if (stream.from) assert.equal(edge.source.port,`port:${stream.from.unit_id}:${stream.from.port_id}`);
    if (stream.to) assert.equal(edge.target.port,`port:${stream.to.unit_id}:${stream.to.port_id}`);
  }
  assert.equal(graph.edges.length,9);
  const pairs = Object.fromEntries(demo.streams.map(s => [s.id,
    [s.from && `${s.from.unit_id}/${s.from.port_id}`, s.to && `${s.to.unit_id}/${s.to.port_id}`]]));
  assert.deepEqual(pairs, {
    feed:[null,'column-01/feed'], overhead:['column-01/top','condenser-01/in'],
    condensate:['condenser-01/out','reflux-drum-01/in'], distillate:['reflux-drum-01/product',null],
    'reflux-in':['reflux-drum-01/reflux','reflux-pump-01/in'], reflux:['reflux-pump-01/out','column-01/reflux'],
    'bottom-draw':['column-01/bottom','reboiler-01/in'], boilup:['reboiler-01/boilup','column-01/boilup'],
    bottoms:['reboiler-01/bottoms',null]
  });
  assert.equal(graph.nodes.find(n=>n.id==='unit:condenser-01').x,graph.nodes.find(n=>n.id==='unit:column-01').x);
  assert.ok(graph.nodes.find(n=>n.id==='unit:reboiler-01').x < graph.nodes.find(n=>n.id==='unit:column-01').x);
});

function requireSymbolData() {
  return createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/pfd-symbols.js');
}

test('物流标注位置由版本快照覆盖，其他物流维持默认值', async () => {
  const fixture = structuredClone(data);
  const streamId = fixture.streams[0].id;
  const edgeId = `stream:${streamId}`;
  const graph = await diagram.layoutDiagram(fixture, symbols, mapping, {}, {}, { [edgeId]: { distance: 0.7, offset: 120 } });
  assert.deepEqual(graph.edges.find(edge => edge.id === edgeId).labels[0].position, { distance: 0.7, offset: 120 });
});

test('用户显式绑定的自定义类型可绘制而不修改工艺端点',async()=>{
  const draft=structuredClone(data);
  draft.units[0].type='filter';
  const lib=[...symbols,{id:'filter-symbol',kind:'filter',shape:'path',path:'M 5 37 L 139 37',color:'#ffffff'}];
  const result=await diagram.layoutDiagram(draft,lib,{...mapping,filter:'filter-symbol'});
  assert.ok(result.nodes.some(x=>x.id==='unit:'+draft.units[0].id && x.data.unitType==='filter'));
  assert.equal(draft.streams[0].to.unit_id,data.streams[0].to.unit_id);
  const fallback = await diagram.layoutDiagram(draft, lib, mapping);
  const fallbackNode = fallback.nodes.find(x => x.id === 'unit:' + draft.units[0].id);
  assert.equal(fallbackNode.data.missingSymbol, true);
  assert.equal(fallbackNode.data.unitType, 'filter');
});

test('界外节点显示完整物流名称、明确来源或去向待定，物流显示已给编号', async () => {
  const model = structuredClone(data);
  const feed = model.streams.find(s => !s.from);
  feed.name = '需要完整展示的很长的原料物流名称';
  feed.tag = '103';
  const graph = await diagram.layoutDiagram(model, symbols, mapping);
  const boundary = graph.nodes.find(n => n.id === `boundary:in:${feed.id}`);
  assert.equal(boundary.attrs.material.text.replaceAll('\n', ''), feed.name);
  assert.ok(boundary.label.includes('来源待定'), '保留 DXF 交换所需的边界文本');
  assert.equal(boundary.attrs.destination.text, '输入 · 来源待定');
  assert.match(boundary.attrs.symbol.d, / Z M /);
  assert.ok(boundary.height > 52);
  const number = graph.edges.find(e => e.id === `stream:${feed.id}`).labels[1];
  assert.equal(number.attrs.label.text, '103');
  assert.equal(number.attrs.leader.y1, 0);
  assert.equal(number.attrs.leader.y2, -8);
  assert.equal(number.attrs.body.y + number.attrs.body.height, -8);
  const output = graph.nodes.find(n => n.id.startsWith('boundary:out:'));
  assert.equal(output.attrs.destination.text, '输出 · 去向待定');
});


test('没有任何工况的物流不重复显示三项待定，模型中的缺失值保持不变', async () => {
  const model=structuredClone(data),s=model.streams[0];s.temperature_k=null;s.pressure_pa_abs=null;s.mass_flow_kg_h=null;s.tag='101';
  const shapes=[{id:'tower',kind:'distillation-column',shape:'pfd-column',color:'#ffffff'},...symbols.slice(1)];
  const result=await diagram.layoutDiagram(model,shapes,mapping),edge=result.edges.find(e=>e.id===`stream:${s.id}`);
  assert.equal(edge.labels[0].attrs.label.text,s.name);assert.equal(edge.labels[1].attrs.label.text,'101');assert.equal(model.streams[0].mass_flow_kg_h,null);
});

test('界外符号呈现明确物料、来源和界区，并为长文本预留空间', async () => {
  const model=structuredClone(data),s=model.streams.find(v=>!v.from);
  s.boundary={side:'from',material:'粗二醇混合原料',location:'上游配料工序',area:'ISBL'};
  const graph=await diagram.layoutDiagram(model,symbols,mapping),n=graph.nodes.find(v=>v.id===`boundary:in:${s.id}`);
  assert.equal(n.attrs.material.text,'粗二醇混合原料');assert.equal(n.attrs.destination.text,'上游配料工序');assert.equal(n.attrs.scope.text,'ISBL');
  s.boundary.location='非常长的来源描述'.repeat(10);const long=await diagram.layoutDiagram(model,symbols,mapping);
  const wrapped=long.nodes.find(v=>v.id===`boundary:in:${s.id}`);assert.ok(wrapped.height>n.height);assert.equal(wrapped.attrs.destination.text.replaceAll('\n',''),s.boundary.location);
});

test('物流编号框沿线位置独立于名称，历史位置仍使用默认编号位置', async () => {
  const model=structuredClone(data),stream=model.streams[0];stream.tag='101';
  const key=`stream:${stream.id}`, offsets={ [key]:{distance:0.7,offset:120,badge_distance:0.2} };
  const graph=await diagram.layoutDiagram(model,symbols,mapping,{}, {}, offsets);
  const edge=graph.edges.find(e=>e.id===key);
  assert.deepEqual(edge.labels[0].position,{distance:0.7,offset:120});
  assert.equal(edge.labels[1].position.distance,0.2);
  const legacy=await diagram.layoutDiagram(model,symbols,mapping,{}, {},{[key]:{distance:0.7,offset:120}});
  assert.equal(legacy.edges.find(e=>e.id===key).labels[1].position.distance,0.5);
});
