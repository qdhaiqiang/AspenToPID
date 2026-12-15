import {test} from 'node:test';
import assert from 'node:assert/strict';
import router from '../src/cljs/aspen_to_pid/frontend/pid-signal-router.js';

test('公用工程控制信号避开长距离重合和设备包围框',()=>{
  const a={x:0,y:0},b={x:300,y:0};
  const lines=[[{x:0,y:0},{x:300,y:0}]],boxes=[{x:100,y:-40,width:100,height:80}];
  const vertices=router.chooseSignalRoute(a,b,lines,boxes);
  assert.equal(vertices.length,2);
  const route=[a,...vertices,b];
  assert.ok(route.slice(1).every((p,i)=>p.x===route[i].x || p.y===route[i].y));
  assert.notEqual(vertices[0].y,0);
  assert.ok(Math.abs(vertices[0].y)>=60);
  assert.deepEqual(router.chooseSignalRoute(a,b,lines,boxes),vertices);
});

test('信号线能先绕开测点旁障碍，再进入控制阀',()=>{
  const a={x:0,y:0},b={x:300,y:200};
  const boxes=[{x:-5,y:30,width:10,height:30},{x:-5,y:-60,width:10,height:30},
    {x:230,y:195,width:40,height:10},{x:330,y:195,width:40,height:10}];
  const vertices=router.chooseSignalRoute(a,b,[],boxes);
  const route=[a,...vertices,b];
  const crosses=(p,q,r)=>p.x===q.x
    ? p.x>r.x && p.x<r.x+r.width && Math.max(p.y,q.y)>r.y && Math.min(p.y,q.y)<r.y+r.height
    : p.y>r.y && p.y<r.y+r.height && Math.max(p.x,q.x)>r.x && Math.min(p.x,q.x)<r.x+r.width;
  assert.ok(route.slice(1).every((p,i)=>boxes.every(box=>!crosses(route[i],p,box))));
  assert.equal(vertices.length,3);
});

test('移动后以当前锚点而非上一帧连接点计算信号路线',()=>{
  const a={x:0,y:0},b={x:300,y:200};
  const view={sourceAnchor:a,targetAnchor:b,sourcePoint:{x:25,y:30},targetPoint:{x:320,y:230},
    graph:{getEdges:()=>[],getNodes:()=>[]},cell:{getSource:()=>({}),getTarget:()=>({})}};
  const points=[a,...router.utilitySignalRouter([],{},view),b];
  assert.ok(points.slice(1).every((p,i)=>p.x===points[i].x || p.y===points[i].y));
});
