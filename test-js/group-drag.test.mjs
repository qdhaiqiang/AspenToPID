import test from 'node:test';
import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
const {begin, move, positions} = createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/group-drag.js');
function node(id, x, y) {return {id:`unit:${id}`, value:{x,y}, visible:true, getData(){return {entityKind:'unit',entityId:id}}, isVisible(){return this.visible}, getPosition(){return {...this.value}}, setPosition(x,y){this.value={x,y}}};}
function setup() {const a=node('a',10,20), b=node('b',100,150), c=node('c',300,300); const graph={getCellById(id){return [a,b,c].find(n=>n.id===id)}}; return {graph,a,b,c};}
test('selected equipment moves as a group, preserving offsets and leaving other equipment untouched', () => {
  const {graph,a,b,c}=setup(), s=begin(graph,['a','b'],a,()=>true);
  a.setPosition(45,-10);move(s);
  assert.deepEqual(positions(s), {'unit:a':{x:45,y:-10},'unit:b':{x:135,y:120}});
  assert.deepEqual(c.getPosition(),{x:300,y:300});
});
test('rejects incomplete, hidden, locked or unrelated selection', () => {
  const {graph,a,b}=setup();
  assert.equal(begin(graph,['b'],a,()=>true),null);
  assert.equal(begin(graph,['a','missing'],a,()=>true),null);
  assert.equal(begin(graph,['a','b'],a,n=>n!==b),null);
  b.visible=false;assert.equal(begin(graph,['a','b'],a,()=>true),null);
});
test('keeps the whole group inside the persisted coordinate bounds', () => {
  const {graph,a,b}=setup();b.setPosition(999995,-999995);
  const s=begin(graph,['a','b'],a,()=>true);a.setPosition(1010,-980);move(s);
  assert.deepEqual(a.getPosition(),{x:15,y:15});
  assert.deepEqual(b.getPosition(),{x:1000000,y:-1000000});
});
