import test from 'node:test';
import assert from 'node:assert/strict';
import review from '../src/cljs/aspen_to_pid/frontend/pfd-review.js';

test('阀门及执行器采用实际绘制轮廓联合包围框，保留真实相交检测', () => {
  assert.deepEqual(review.paintedBox([[20,36,56,28],[44,18,8,18]]),[19,17,58,48]);
  assert.equal(review.paintedBox([]),null);
  assert.deepEqual(review.paintedBox([[12,6,52,52],[NaN,0,1,1]]),[11,5,54,54]);
});

test('文字可读宽度仅按实际检查依据和字号估算', () => {
  assert.equal(review.readableWidthEstimate(420, 1.7),1236);
  assert.equal(review.readableWidthEstimate(1000, 4.05),1235);
  for(const [width,font] of [[0,1],[420,0],[420,5],[NaN,1],[420,Infinity]])
    assert.equal(review.readableWidthEstimate(width,font),null);
});

test('图签不在检查范围的提示单独说明，不计作图面错误', () => {
  const result=review.summarize({status:'WARN',findings:[
    {code:'MISSING_TITLE',severity:'WARN'},{code:'MISSING_FOOTER',severity:'WARN'},
    {code:'WHITESPACE_POCKET',severity:'WARN'},{code:'FLOW_DIRECTION',severity:'INFO'}]});
  assert.equal(result.errors,0);assert.equal(result.warnings,1);
  assert.deepEqual(result.findings.map(x=>x.code),['WHITESPACE_POCKET','FLOW_DIRECTION']);
  assert.equal(result.hasFrameNotice,true);
});

test('检查结果标注编号和设备编号映射到对应的图面对象', () => {
  const textElement={textContent:'S-102 物流',querySelector:()=>({textContent:'S-102 · 塔顶气相'}),
    closest:selector=>selector==='.x6-cell'?{getAttribute:()=> 'stream:overhead'}:{id:'label-element'}};
  const cells={'unit:column-01':{getData:()=>({entityId:'column-01',tag:'T-101',name:'连续精馏塔'})}};
  const graph={getCellById:id=>cells[id],findViewByCell:()=>({container:{id:'tower-element'}})};
  const targets=review.findingTargets({objects:['label0','unit:column-01']},[textElement],graph);
  assert.deepEqual(targets.map(x=>x.label),['标注“S-102 · 塔顶气相”','T-101 · 连续精馏塔 [column-01]']);
  assert.deepEqual(targets.map(x=>x.cellId),['stream:overhead','unit:column-01']);
  assert.equal(review.findingTargets({objects:['label9','missing']},[textElement],graph).length,0);
});

test('跨线跳跃使用实际中心线，保留真实斜段及端点', () => {
  const view = { sourcePoint: { x: 0, y: 10 }, routePoints: [{ x: 20, y: 10 }, { x: 20, y: 40 }],
    targetPoint: { x: 40, y: 40 } };
  assert.deepEqual(review.routeCenterline(view), [[0, 10], [20, 10], [20, 40], [40, 40]]);
  view.routePoints = [{ x: 20, y: 25 }];
  assert.deepEqual(review.routeCenterline(view), [[0, 10], [20, 25], [40, 40]]);
  view.routePoints = [{ x: Infinity, y: 25 }];
  assert.equal(review.routeCenterline(view), null);
  assert.equal(review.routeCenterline({}), null);
});

test('备用走线提示仅列当前仍使用回退的物流', () => {
  const fallback = {id:'stream:s1',getData:()=>({entityKind:'stream',entityId:'s1',tag:'S-1',name:'原料'})};
  const normal = {id:'stream:s2',getData:()=>({entityKind:'stream',entityId:'s2',name:'产品'})};
  const other = {id:'note:n',getData:()=>({entityKind:'annotation'})};
  const views = new Map([[fallback,{__aspenRouteFallback:true}],[normal,{__aspenRouteFallback:false}],[other,{__aspenRouteFallback:true}]]);
  const graph = {getEdges:()=>[fallback,normal,other],findViewByCell:edge=>views.get(edge),getCellById:id=>[fallback,normal,other].find(edge=>edge.id===id)};
  assert.deepEqual(review.routingFallbackLabels(graph), ['S-1 · 原料 [s1]']);
  views.get(fallback).__aspenRouteFallback = false;
  assert.deepEqual(review.routingFallbackLabels(graph), []);
});

test('已知图例检查端口、引线数据及渲染路径的一致性，未知图例不作推断', () => {
  const port = {id:'p1',x:0,y:25,lead:[[0,25],[10,25],[20,25]]};
  let actual = {args:{x:0,y:25}}, path = 'M 5 5 L 5 50 M 0 25 L 10 25 L 20 25';
  const node = {id:'unit:u1',getData:()=>({entityKind:'unit',engineeringShape:'pfd-column',portPositions:[port]}),
    getPort:()=>actual,attr:()=>path};
  const generic = {getData:()=>({entityKind:'unit',engineeringShape:null})};
  const graph = {getNodes:()=>[node,generic]};
  assert.deepEqual(review.portLeadFindings(graph),[]);
  port.y=30;
  assert.equal(review.portLeadFindings(graph)[0].code,'PORT_LEAD_MISMATCH');
  port.y=25;actual={args:{x:0,y:30}};
  assert.equal(review.portLeadFindings(graph)[0].severity,'ERROR');
  actual={args:{x:0,y:25}};path='M 5 5 L 5 50';
  assert.deepEqual(review.portLeadFindings(graph)[0].objects,['unit:u1']);
  path='M 0 25 L 10 25 L 20 25';port.lead=null;
  assert.equal(review.portLeadFindings(graph)[0].code,'PORT_LEAD_MISMATCH');
});
