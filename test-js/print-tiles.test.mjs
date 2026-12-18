import {test} from 'node:test';
import assert from 'node:assert/strict';
import {plan,pageIndex} from '../src/cljs/aspen_to_pid/frontend/print-tiles.js';

test('A3 在同一缩放比例完整覆盖文字及设备，自动水平和垂直接图',()=>{
  const boxes=Array.from({length:180},(_,i)=>({x:(i%30)*200+5,y:Math.floor(i/30)*290+10,width:178,height:130}));
  const tiles=plan({x:-12,y:-50,width:6248,height:1712},boxes,15,1468,805);
  assert.ok(tiles.length>1);
  assert.equal(new Set(tiles.map(t=>t.scale)).size,1);
  for(const t of tiles){
    assert.ok(t.minPt>=5.5-1e-5);
    assert.ok((t.right-t.left)*t.scale<=1468.1);
    assert.ok((t.bottom-t.top)*t.scale<=805.1);
    for(const link of t.links){
      const [dir,n]=link.split(' ');
      const opposite={'左接':'右接','右接':'左接','上接':'下接','下接':'上接'}[dir];
      assert.ok(tiles[Number(n)-1].links.includes(opposite+' '+t.n));
    }
  }
  for(const b of boxes) assert.ok(tiles.some(t=>t.left<=b.x && t.top<=b.y && t.right>=b.x+b.width && t.bottom>=b.y+b.height));
});
test('小图保留单页，大于图幅的单件和未知字号不缩印放行',()=>{
  const b={x:0,y:0,width:2000,height:200};
  assert.equal(plan(b,[b],18,1400,810).length,1);
  assert.throws(()=>plan(b,[b],5,1400,810));
  assert.throws(()=>plan(b,[],Infinity,1400,810));
});

test('全局分幅不重复设备、标注或连线，末幅不再只剩尾段',()=>{
  const objects=[[163,475],[770,1144],[1161,2725],[2738,4319],[4385,6147]]
    .map(([x,end])=>({x,y:28,width:end-x,height:220}));
  const pages=plan({x:0,y:0,width:6160,height:1624},objects,15,1468,805);
  assert.equal(pages.length,3);
  for(let i=1;i<pages.length;i++) assert.equal(pages[i-1].right,pages[i].left);
  assert.ok(pages[2].right-pages[2].left>1700);
  for(const b of objects)assert.equal(pages.filter(t=>b.x<t.right && b.x+b.width>t.left).length,1);
});
test('找不到完整接图通道时阻止裁断，不暗中重复或缩小',()=>{
  const b={x:0,y:0,width:2700,height:200};
  assert.throws(()=>plan(b,[{...b,width:1500},{...b,x:1300,width:1400}],10,1300,800),/接图区/);
});

test('接图索引按实际路径识别去回两次穿越，标明双向相邻关系',()=>{
  const graph={
    getNodes:()=>[{getData:()=>({entityKind:'unit',tag:'E-2'}),getBBox:()=>({x:144,y:50,width:10,height:20})}],
    getEdges:()=>[{getData:()=>({entityKind:'stream',tag:'L-01'}),id:'line'}],
    findViewByCell:()=>({sourcePoint:{x:5,y:80},routePoints:[{x:165,y:80},{x:165,y:20}],targetPoint:{x:5,y:20}})};
  const tiles=[{n:1,left:0,right:100,top:0,bottom:100},{n:2,left:100,right:200,top:0,bottom:100}];
  const a=pageIndex(graph,tiles[0],tiles),b=pageIndex(graph,tiles[1],tiles);
  assert.deepEqual(a.crossings.map(x=>[x.at,x.page,x.dir]),[[20,2,'右'],[80,2,'右']]);
  assert.deepEqual(b.crossings.map(x=>[x.at,x.page,x.dir]),[[20,1,'左'],[80,1,'左']]);
  assert.equal(a.units.length,0);
  assert.equal(b.units[0].label,'E-2');
});
