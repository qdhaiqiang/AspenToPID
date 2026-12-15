import test from 'node:test';
import assert from 'node:assert/strict';
import labels from '../src/cljs/aspen_to_pid/frontend/auto-labels.js';
import diagram from '../src/cljs/aspen_to_pid/frontend/diagram.js';

test('折线路径保留每个真实拐角供标注避让',()=>{
 const original=globalThis.DOMPoint;
 globalThis.DOMPoint=class {constructor(x,y){this.x=x;this.y=y;} matrixTransform(){return {x:this.x,y:this.y};}};
 try {
  const matrix={inverse(){return {multiply(){return {};}};}};
  const viewport={getCTM:()=>matrix},path={getTotalLength:()=>101,getCTM:()=>({}),
    getAttribute:()=> 'M 0 0 L 100 0 L 100 1',getPointAtLength:()=>{throw Error('不应采样切角');}};
  assert.deepEqual(labels.samplePath(path,viewport),[{x:0,y:0},{x:100,y:0},{x:100,y:1}]);
 } finally {globalThis.DOMPoint=original;}
});

test('管线号横向避让后引线仍连接原管线',async()=>{
 const {default:pid}=await import('../src/cljs/aspen_to_pid/frontend/branch-pid-labels.js');
 const view={getLabelTransformationMatrix:p=>({a:1,b:0,c:0,d:1,e:100+p.offset,f:200})};
 const attrs={body:{x:-44,y:-42,width:88,height:34},leader:{stroke:'#000'}};
 assert.deepEqual(pid.badgeLeader(view,{distance:.5,offset:55},attrs),
  {stroke:'#000',x1:-55,y1:0,x2:-44,y2:-8});
});

test('设备名称仅在邻近位置可避开管线和其他文字时自动移动',()=>{
 const box={x:42,y:178,w:132,h:14},lead={points:[{x:72,y:170},{x:72,y:200}]};
 assert.equal(labels.chooseUnitLabelShift(box,[],[]),0);
 const shift=labels.chooseUnitLabelShift(box,[lead],[]);assert.equal(shift,60);
 assert.ok(box.x+shift>72+4);
 assert.equal(labels.chooseUnitLabelShift(box,[lead],[{x:-200,y:170,w:600,h:40}]),0);
 assert.equal(labels.chooseUnitLabelShift(box,[lead],[{x:90,y:170,w:250,h:40}]),-120);
});
test('客户图例设备名称避开用户文字，拥挤时使用竖向偏移且不修改文字',()=>{
 const label={x:100,y:100,w:75,h:20}, note={x:130,y:95,w:110,h:30};
 const original=structuredClone(note);
 const moved=labels.chooseUnitLabelOffset(label,[],[note]);
 assert.ok(moved.x || moved.y);
 const placed={...label,x:label.x+moved.x,y:label.y+moved.y};
 assert.ok(placed.x+placed.w<=note.x || placed.x>=note.x+note.w || placed.y+placed.h<=note.y || placed.y>=note.y+note.h);
 assert.deepEqual(note,original);
 const noRoom=labels.chooseUnitLabelOffset(label,[],[{x:-200,y:90,w:700,h:50}]);
 assert.equal(noRoom.x,0);assert.ok(noRoom.y);
 assert.deepEqual(labels.chooseUnitLabelOffset(label,[],[{x:-500,y:-500,w:1500,h:1500}]),{x:0,y:0,unresolved:true});
});

test('自动标注绕开设备且保留手动标注',()=>{
 const points=[{x:0,y:0},{x:300,y:0}];
 const e={id:'stream:a',points,width:80,height:20,position:{distance:0.5,offset:0}};
 const out=labels.choosePositions({obstacles:[{x:110,y:-20,w:80,h:40}],edges:[e]});
 assert.ok(out['stream:a'].offset!==0 || out['stream:a'].distance!==0.5);
 assert.deepEqual(labels.choosePositions({obstacles:[],edges:[{...e,pinned:true}]}),{});
});
test('物流号沿原线路避让设备，保留短引线并适配水平和垂直线段',()=>{
 const points=[{x:0,y:0},{x:300,y:0}],matrix=x=>({a:1,b:0,c:0,d:1,e:x,f:0});
 const edge={id:'stream:a',points,distance:0.5,candidates:[0.5,0.3,0.7].map(distance=>({distance,rect:labels.badgeBox(matrix(300*distance),34,17)}))};
 assert.deepEqual(labels.badgeBox(matrix(150),34,17),{x:133,y:-25,w:34,h:17});
 const chosen=labels.chooseBadgePositions({edges:[edge],lines:[edge],obstacles:[{x:130,y:-30,w:40,h:25}]})['stream:a'];
 assert.notEqual(chosen.distance,0.5);
 assert.ok(chosen.rect.x+chosen.rect.w<=130 || chosen.rect.x>=170);
 assert.deepEqual(labels.badgeBox({a:0,b:1,c:-1,d:0,e:0,f:150},34,17),{x:8,y:133,w:17,h:34});
 assert.equal(labels.badgeBox(null,34,17),null);
});
test('物流号可在另一侧避让，仍无空位时保留冲突信息',()=>{
 const edge={id:'stream:a',distance:0.5,side:'above',candidates:[
   {distance:0.5,side:'above',rect:{x:20,y:-30,w:20,h:10}},
   {distance:0.5,side:'below',rect:{x:20,y:8,w:20,h:10}}]};
 const obstacles=[{x:0,y:-40,w:80,h:25}];
 let choice=labels.chooseBadgePositions({edges:[edge],lines:[],obstacles,padding:4})['stream:a'];
 assert.equal(choice.side,'below');assert.equal(choice.distance,0.5);assert.ok(choice.score<10000);
 choice=labels.chooseBadgePositions({edges:[edge],lines:[],obstacles:[...obstacles,{x:0,y:5,w:80,h:20}],padding:4})['stream:a'];
 assert.ok(choice.score>=100000);
});
test('物流文字使用实测变换计算避让区域',()=>{
 const edge={id:'stream:a',points:[{x:0,y:0},{x:300,y:0}],width:20,height:10,position:{distance:0.5,offset:0},
   rectForPosition:p=>({x:300*p.distance-10,y:p.offset-5,w:20,h:10})};
 const result=labels.choosePositions({edges:[edge],obstacles:[{x:130,y:-10,w:40,h:20}],offsets:[35]});
 assert.ok(result['stream:a'].distance!==0.5 || result['stream:a'].offset!==0);
});
test('PFD 可为自动名称留出更大安全距离，固定名称保持原位',()=>{
 const edge={id:'stream:a',points:[{x:0,y:0},{x:300,y:0}],width:20,height:10,position:{distance:0.5,offset:0}};
 const options={edges:[edge],lines:[],obstacles:[{x:138,y:9,w:24,h:10}],offsets:[35]};
 assert.deepEqual(labels.choosePositions(options)['stream:a'],{distance:0.5,offset:0});
 assert.notDeepEqual(labels.choosePositions({...options,padding:6})['stream:a'],{distance:0.5,offset:0});
 assert.deepEqual(labels.choosePositions({...options,padding:6,edges:[{...edge,pinned:true}]}),{});
});
test('自动整理等待每条物流及其编号渲染，不能仅凭文字总数判断',()=>{
 const edge=id=>({id,getData:()=>({entityKind:'stream'}),getLabels:()=>[{},{}]});
 const graph={getEdges:()=>[edge('s1'),edge('s2')]};
 const element=(id,badge=true,pathLength=100)=>({getAttribute:()=>id,querySelector:selector=>{
   if(selector.includes('data-index="0"'))return {};
   if(selector.includes('data-index="1"'))return badge?{}:null;
   if(selector.startsWith('path'))return {getTotalLength:()=>pathLength};
   return null;
 }});
 let elements=[element('s1')],container={querySelectorAll:()=>elements};
 assert.equal(labels.streamsRendered(graph,container),false);
 elements=[element('s1'),element('s2',false)];assert.equal(labels.streamsRendered(graph,container),false);
 elements=[element('s1'),element('s2',true,0)];assert.equal(labels.streamsRendered(graph,container),false);
 elements=[element('s1'),element('s2')];assert.equal(labels.streamsRendered(graph,container),true);
});
test('自动摆放只移动未固定设备且避开已保存位置',()=>{
 const children=[{id:'fixed',width:100,height:100},{id:'new',width:100,height:100}], pos=new Map([['fixed',{x:0,y:0}],['new',{x:10,y:10}]]);
 const got=diagram.placeUnpinned(children,pos,new Set(['fixed']));
 assert.deepEqual(got.get('fixed'),{x:0,y:0});
 const p=got.get('new');assert.ok(p.x>=130 || p.x+130<=0 || p.y>=130 || p.y+130<=0);
});

test('相对布局使用实际尺寸，且名称不唯一时拒绝猜测',async()=>{
 const {default:proposal}=await import('../src/cljs/aspen_to_pid/frontend/change-proposal.js');
 const model={units:[{id:'tower',name:'连续精馏塔'},{id:'cooler',name:'塔顶冷凝器'}],streams:[]};
 const positions={'unit:tower':{x:100,y:300},'unit:cooler':{x:500,y:20}}, dimensions={'unit:tower':{width:100,height:350},'unit:cooler':{width:140,height:100}};
 const result=proposal.proposeChange('把冷凝器放在精馏塔上方',model,positions,{}, {dimensions});
 assert.deepEqual(result.after,{x:80,y:100});assert.equal(result.relative.reference_id,'tower');
 const ambiguous={...model,units:[...model.units,{id:'cooler2',name:'另一冷凝器'}]};
 assert.throws(()=>proposal.proposeChange('把冷凝器放在精馏塔上方',ambiguous,positions,{}, {dimensions}),/不唯一/);
});
test('聊天按设备名或位号识别正上方、正下方和两侧的位置指令',async()=>{
 const {default:proposal}=await import('../src/cljs/aspen_to_pid/frontend/change-proposal.js');
 const {default:actions}=await import('../src/cljs/aspen_to_pid/frontend/edit-actions.js');
 const model={units:[{id:'tower',tag:'T-101',name:'连续精馏塔'},{id:'cooler',tag:'E-101',name:'塔顶冷凝器'}],streams:[]};
 const positions={'unit:tower':{x:100,y:300},'unit:cooler':{x:500,y:20}};
 const dimensions={'unit:tower':{width:100,height:350},'unit:cooler':{width:140,height:100}};
 const plan=text=>proposal.proposeChange(text,model,positions,{}, {dimensions});
 for(const [command,direction,after] of [
   ['塔顶冷凝器移动到精馏塔正上方','above',{x:80,y:100}],
   ['请把 E-101 放在 T-101 的正下方。','below',{x:80,y:750}],
   ['冷凝器挪到连续精馏塔左侧','left',{x:-140,y:425}],
   ['将设备 E-101 移至设备 T-101 的右边','right',{x:300,y:425}],
 ]) {
   assert.equal(actions.handles(command),false);
   const result=plan(command);
   assert.equal(result.id,'cooler');assert.equal(result.relative.reference_id,'tower');
   assert.equal(result.relative.direction,direction);assert.deepEqual(result.after,after);
 }
 assert.throws(()=>plan('塔顶冷凝器不要移动到精馏塔正上方'));
 assert.throws(()=>plan('塔顶冷凝器移动到吸收塔正上方'),/吸收塔/);
 assert.throws(()=>plan('E-101移动到塔顶冷凝器正上方'),/相同/);
 const tall = proposal.proposeChange('塔顶冷凝器移动到精馏塔正上方',model,positions,{},{
   dimensions:{'unit:tower':{width:144,height:470},'unit:cooler':{width:144,height:200}}});
 assert.equal(tall.relative.gap,200);
 assert.deepEqual(tall.after,{x:100,y:-100});
});
test('自然语言靠近保持原有方位，拒绝不唯一参照或已经过近的设备',async()=>{
 const {default:proposal}=await import('../src/cljs/aspen_to_pid/frontend/change-proposal.js');
 const model={units:[{id:'tower',name:'连续精馏塔'},{id:'cooler',name:'塔顶冷凝器'}],streams:[]};
 const positions={'unit:tower':{x:100,y:300},'unit:cooler':{x:80,y:20}}, dimensions={'unit:tower':{width:100,height:350},'unit:cooler':{width:140,height:100}};
 const text='塔顶冷凝器跟精馏塔应该是紧挨着，不应该离这么远';
 const result=proposal.proposeChange(text,model,positions,{}, {dimensions});
 assert.deepEqual(result.after,{x:80,y:170});assert.equal(result.relative.direction,'above');assert.equal(result.relative.gap,30);
 const ambiguous={...model,units:[...model.units,{id:'tower2',name:'备用精馏塔'}]};
 assert.throws(()=>proposal.proposeChange(text,ambiguous,positions,{}, {dimensions}),/不唯一/);
 assert.throws(()=>proposal.proposeChange(text,model,{...positions,'unit:cooler':{x:80,y:170}}, {}, {dimensions}),/无需继续靠近/);
 assert.throws(()=>proposal.proposeChange('塔顶冷凝器跟塔不要紧挨着',model,positions,{}, {dimensions}));
 assert.throws(()=>proposal.proposeChange('塔顶冷凝器跟塔应该紧挨着',model,positions,{}, {dimensions}),/不唯一/);
 assert.throws(()=>proposal.proposeChange('精馏塔跟精馏塔应该紧挨着',model,positions,{}, {dimensions}));
 assert.throws(()=>proposal.proposeChange('塔顶冷凝器跟精馏塔应该紧挨着，但不要移动',model,positions,{}, {dimensions}));
});
test('预览列出受影响物流、手工折线与目标位置碰撞',async()=>{
 const {default:preview}=await import('../src/cljs/aspen_to_pid/frontend/proposal-preview.js');
 const model={units:[{id:'a',name:'设备 A'},{id:'b',name:'设备 B'}],streams:[{id:'s',name:'物流',from:{unit_id:'a'},to:{unit_id:'b'}}]};
 const impact=preview.affected({operation:'move',kind:'unit',id:'a',after:{x:30,y:30}},model,{'stream:s':[]},{items:[{stream_id:'s'}]},
   {'unit:b':{x:50,y:50}},{'unit:a':{width:30,height:30},'unit:b':{width:40,height:40}});
 assert.equal(impact.streams.length,1);assert.equal(impact.manualRoutes,1);assert.equal(impact.candidates,1);assert.equal(impact.overlaps[0].id,'b');
});

test('候选图标注考虑其他线路，并报告固定标注的剩余接触',()=>{
 const edge={id:'pid-stream:a:a',points:[{x:0,y:0},{x:300,y:0}],width:80,height:20,position:{distance:0.5,offset:0},pinned:true};
 const report=[];
 const result=labels.choosePositions({edges:[edge],obstacles:[{x:100,y:-15,w:100,h:30}],
   lines:[{points:[{x:150,y:-100},{x:150,y:100}]}],report});
 assert.deepEqual(result,{});assert.equal(report.length,1);assert.equal(report[0].pinned,true);
 assert.ok(report[0].boxes>0);assert.ok(report[0].lines>0);
});

test('支路 P&ID 标注规模超限明确返回未完成',async()=>{
 const {default:module}=await import('../src/cljs/aspen_to_pid/frontend/branch-pid-labels.js');
 const result=module.placeBranchPidLabels({getEdges:()=>Array(121)}, {querySelector:()=>({})});
 assert.equal(result.complete,false);assert.match(result.reason,/上限/);
});

test('支路 P&ID 标注尚未渲染时不能误报整理完成',async()=>{
 const {default:module}=await import('../src/cljs/aspen_to_pid/frontend/branch-pid-labels.js');
 const matrix={inverse:()=>matrix,multiply:()=>matrix};
 const viewport={getCTM:()=>matrix};
 const path={getTotalLength:()=>100,getCTM:()=>matrix,getPointAtLength:x=>({matrixTransform:()=>({x,y:0})})};
 const element={getAttribute:()=> 'stream:feed',querySelector:selector=>selector.startsWith('path')?path:null};
 const container={querySelector:()=>viewport,querySelectorAll:selector=>selector==='.x6-edge'?[element]:[]};
 const graph={getNodes:()=>[],getEdges:()=>[{id:'stream:feed',getData:()=>({entityKind:'stream'}),getLabels:()=>[{}]}]};
 const result=module.placeBranchPidLabels(graph,container);
 assert.equal(result.complete,false);assert.match(result.reason,/尚未渲染/);
});

test('可为指定示意图扩大候选偏移，同时保留默认布局规则',()=>{
 const edge={id:'stream:s',points:[{x:0,y:0},{x:300,y:0}],width:60,height:20,position:{distance:0.5,offset:0}};
 const obstacles=[{x:-1000,y:-210,w:2300,h:420}];
 const normal=[],extended=[];
 labels.choosePositions({edges:[edge],obstacles,report:normal});
 labels.choosePositions({edges:[edge],obstacles,offsets:[240,-240],report:extended});
 assert.ok(normal[0].boxes>0);assert.equal(extended[0].boxes,0);
});


test('PFD 自动标注优先靠近所属线而非其他线，固定位置保持原样',()=>{
 const a={id:'stream:a',points:[{x:0,y:0},{x:300,y:0}],width:20,height:10,position:{distance:0.5,offset:40}};
 const b={id:'stream:b',points:[{x:0,y:60},{x:300,y:60}]};
 const spec={edges:[a],lines:[a,b],obstacles:[],offsets:[-35],preferOwner:true};
 assert.equal(labels.choosePositions(spec)['stream:a'].offset,-35);
 assert.deepEqual(labels.choosePositions({...spec,edges:[{...a,pinned:true}]}),{});
 assert.equal(labels.choosePositions({...spec,preferOwner:false})['stream:a'].offset,40);
});

test('P&ID 自动编号避开候选，保留固定编号并标记无法避让的情况',async()=>{
 const {default:module}=await import('../src/cljs/aspen_to_pid/frontend/branch-pid-labels.js');
 const PreviousDOMPoint=globalThis.DOMPoint;
 class Point {constructor(x,y){this.x=x;this.y=y} matrixTransform(m){return new Point(m.a*this.x+m.c*this.y+m.e,m.b*this.x+m.d*this.y+m.f)}}
 const matrix=(x=0,y=0)=>({a:1,b:0,c:0,d:1,e:x,f:y,inverse(){return matrix(-this.e,-this.f)},multiply(o){return matrix(this.e+o.e,this.f+o.f)}});
 globalThis.DOMPoint=Point;
 function fixture(obstacle,badgeRendered=true,kind="stream"){
  let labels=[{position:{distance:0.5,offset:35}},...(kind==="stream"?[{position:{distance:0.5,offset:0}}]:[])];
  const position=i=>matrix(300*labels[i].position.distance,labels[i].position.offset);
  const viewport={getCTM:()=>matrix()},group={getCTM:()=>position(0)};
  const text={getBBox:()=>({x:-35,y:-5,width:70,height:10}),getCTM:()=>position(0),closest:()=>group};
  const badge={getBBox:()=>({x:-17,y:-25,width:34,height:17}),getCTM:()=>position(1),getAttribute:k=>k==='width'?'34':'17'};
  const path={getTotalLength:()=>300,getCTM:()=>matrix(),getPointAtLength:x=>new Point(x,0)};
  const element={getAttribute:()=> 'stream:s',querySelector:selector=>selector.startsWith('path')?path:selector.includes('data-index="1"')?(badgeRendered?badge:null):selector.includes('text')?text:null};
  const edge={id:'stream:s',getData:()=>({entityKind:kind,entityId:'s'}),getLabels:()=>labels,setLabels:next=>{labels=next}};
  const graph={getNodes:()=>[{getBBox:()=>({x:obstacle.x,y:obstacle.y,width:obstacle.w,height:obstacle.h})}],getEdges:()=>[edge],getCellById:()=>edge,
    findViewByCell:()=>({getLabelTransformationMatrix:p=>matrix(300*p.distance,p.offset)})};
  const container={querySelector:()=>viewport,querySelectorAll:selector=>selector==='.x6-edge'?[element]:[]};
  return {graph,container,getLabels:()=>labels};
 }
 try {
  const signal=fixture({x:130,y:20,w:40,h:30},false,'pid-signal');const signalResult=module.placeBranchPidLabels(signal.graph,signal.container,{});
  assert.equal(signalResult.complete,true);assert.equal(signalResult.changed,true);assert.notDeepEqual(signal.getLabels()[0].position,{distance:0.5,offset:35});assert.deepEqual(signalResult.unresolved,[]);
  const notRendered=fixture({x:130,y:-30,w:40,h:40},false);assert.equal(module.placeBranchPidLabels(notRendered.graph,notRendered.container,{}).reason,'部分编号尚未渲染');
  const free=fixture({x:130,y:-30,w:40,h:40});const moved=module.placeBranchPidLabels(free.graph,free.container,{});
  assert.equal(moved.complete,true);assert.ok(free.getLabels()[1].position.distance!==0.5 || free.getLabels()[1].position.offset!==0);
  const pinned=fixture({x:130,y:-30,w:40,h:40});const pinnedResult=module.placeBranchPidLabels(pinned.graph,pinned.container,{'stream:s':{badge_distance:0.5}});
  assert.equal(pinned.getLabels()[1].position.distance,0.5);assert.ok(pinnedResult.unresolved.includes('stream:s'));
  const blocked=fixture({x:-100,y:-100,w:500,h:200});const result=module.placeBranchPidLabels(blocked.graph,blocked.container,{});
  assert.equal(blocked.getLabels()[1].position.distance,0.5);assert.ok(result.unresolved.includes('stream:s'));
 } finally {globalThis.DOMPoint=PreviousDOMPoint;}
});


test('P&ID 编号无法避让时，后续编号仍避开其实际保留的位置',()=>{
 const a={id:'a',distance:0.5,candidates:[{distance:0.5,rect:{x:0,y:0,w:40,h:10}},{distance:0.7,rect:{x:70,y:0,w:40,h:10}}]};
 const b={id:'b',distance:0.5,candidates:[{distance:0.5,rect:{x:30,y:0,w:20,h:10}},{distance:0.7,rect:{x:150,y:0,w:20,h:10}}]};
 const obstacles=[{x:0,y:0,w:10,h:10},{x:20,y:0,w:5,h:10},{x:70,y:0,w:5,h:10}];
 const choices=labels.chooseBadgePositions({edges:[a,b],lines:[],obstacles,keepOnConflict:true});
 assert.equal(choices.a.distance,0.5);assert.equal(choices.a.unresolved,true);assert.equal(choices.b.distance,0.7);
});

test('P&ID 编号粗搜索受阻时细搜狭窄空隙，找到空位才移动',()=>{
 const candidate=distance=>({distance,rect:{x:606+273.2*distance-50,y:582,w:100,h:46}});
 const coarse=[0.5,0.4,0.6,0.3,0.7,0.2,0.8,0.1,0.9].map(candidate);
 const obstacles=[{x:459,y:530,w:144,h:200},{x:705.5,y:500,w:76,h:96},{x:884,y:530,w:144,h:200}];
 let calls=0;
 const edge={id:'feed',distance:0.5,candidates:coarse,refine:()=>{calls++;return Array.from({length:99},(_,i)=>candidate((i+1)/100))}};
 const result=labels.chooseBadgePositions({edges:[edge],lines:[],obstacles,keepOnConflict:true});
 assert.equal(calls,1);assert.equal(result.feed.distance,0.18);assert.ok(!result.feed.unresolved);
 calls=0;labels.chooseBadgePositions({edges:[edge],lines:[],obstacles:[],keepOnConflict:true});assert.equal(calls,0);
});

test('编号引线避开公用工程框，即使编号文字本身已经避开',async()=>{
  const {chooseBadgePositions}=await import('../src/cljs/aspen_to_pid/frontend/auto-labels.js');
  const candidates=[50,100].map(x=>({distance:x/200,rect:{x:x-15,y:0,w:30,h:15},
    leader:[{x,y:80},{x,y:15}]}));
  const result=chooseBadgePositions({obstacles:[{x:30,y:35,w:40,h:25}],lines:[],
    edges:[{id:'b',distance:.25,candidates}]});
  assert.equal(result.b.distance,.5);
});
