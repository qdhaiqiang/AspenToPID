import test from 'node:test';
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
const drawing=createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/drawing-tools.js');
test('文字和线条分别生成可选择节点与线，未知类型拒绝',()=>{
 const text={id:'t1',kind:'text',position:{x:10,y:20},text:'合成文字'};
 const line={id:'a1',kind:'polyline',points:[{x:1,y:2},{x:3,y:4}]};
 const nodes=[],edges=[];drawing.renderAnnotations({addNode:x=>nodes.push(x),addEdge:x=>edges.push(x)},[text,line]);
 assert.equal(nodes[0].id,'annotation:t1');assert.equal(nodes[0].data.entityKind,'annotation-text');assert.equal(nodes[0].attrs.label.text,'合成文字');
 assert.deepEqual([nodes[0].x,nodes[0].y],[10,20]);assert.equal(edges[0].id,'annotation:a1');
 assert.throws(()=>drawing.renderAnnotations({addNode(){},addEdge(){}},[{kind:'unknown'}]),/不支持/);
});

test('图面文字属于标注图层，图层锁定时不可移动',()=>{
 const layers=createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/layer-presentation.js');
 const text={getData:()=>({entityKind:'annotation-text'})};
 assert.equal(layers.layerFor(text),'annotations');assert.equal(layers.locked(text,{annotations:{locked:true}}),true);
});
