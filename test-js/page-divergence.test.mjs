import test from 'node:test';
import assert from 'node:assert/strict';
import divergence from '../src/cljs/aspen_to_pid/frontend/page-divergence.js';

test('same-case independent pages report real data differences, ignoring object ordering', () => {
  const current={case_id:'c',units:[{id:'u1',name:'A'},{id:'u2',name:'B'}],streams:[{id:'s',temperature_k:null}]};
  const reordered={streams:[{temperature_k:null,id:'s'}],units:[{name:'B',id:'u2'},{name:'A',id:'u1'}],case_id:'c',
    drawing_rules:{require_equipment_tags:true},engineering_basis:{utilities:'待定'}};
  const changed=structuredClone(current); changed.streams[0].temperature_k=300;
  const page=(id,model)=>({id,title:id,kind:'pfd',snapshot:{case:model}});
  const book={active_id:'a',sheets:[page('a',current),page('same',reordered),page('changed',changed),page('other',{case_id:'other'})]};
  assert.deepEqual(divergence.differingPages(book),[{id:'changed',title:'changed',kind:'pfd'}]);
  assert.deepEqual(divergence.differingPages(book,{a:'one',same:'one',changed:'two'}),[]);
  assert.deepEqual(divergence.differingPages(book,{a:'one',same:'one',changed:'one'}),[{id:'changed',title:'changed',kind:'pfd'}]);
  assert.deepEqual(divergence.differingPages(book,{a:'one'}),[{id:'changed',title:'changed',kind:'pfd'}]);
  assert.deepEqual(divergence.differingPages({...book,active_id:'missing'}),[]);
});

test('差异明细按 ID 匹配对象、区分待定与缺失，并对长列表提示截断', () => {
  const current={case_id:'c',units:[{id:'a',name:'A'},{id:'b',name:'B'}],streams:[{id:'s',temperature_k:null}]};
  const other={case_id:'c',units:[{id:'b',name:'B'},{id:'a',name:'changed'}],streams:[{id:'s'}]};
  const page=(id,model)=>({id,title:id,snapshot:{case:model}});
  const book={active_id:'a',sheets:[page('a',current),page('b',other)]};
  const result=divergence.pageDifferences(book,'b');
  assert.deepEqual(result.items.map(x=>x.path),['/streams[id=s]/temperature_k','/units[id=a]/name']);
  assert.equal(result.items[0].before_present,true); assert.equal(result.items[0].after_present,false);
  assert.equal(result.items[0].before,null);
  assert.equal(divergence.pageDifferences(book,'b',1).truncated,true);
  assert.deepEqual(divergence.pageDifferences(book,'missing').items,[]);
});
