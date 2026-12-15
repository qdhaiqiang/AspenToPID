import test from 'node:test';
import assert from 'node:assert/strict';
import journal from '../src/cljs/aspen_to_pid/frontend/change-journal.js';
import customer from '../src/cljs/aspen_to_pid/frontend/customer-symbols-v2.js';

test('复制大型客户图例时分项记录全部矢量数据', () => {
  const entry = customer.symbols.find(item => item.name === '表面蒸发式空冷器');
  assert.ok(JSON.stringify(entry.geometry).length > 4000);
  const symbol = {id: entry.id, kind: 'heat-exchanger', vector_snapshot: entry.geometry};
  const added = journal.changes({symbols: []}, {symbols: [symbol]});
  const removed = journal.changes({symbols: [symbol]}, {symbols: []});
  assert.ok(added.length > 1 && added.length <= 300);
  assert.equal(added.length, removed.length);
  assert.ok(added.every(change => !change.before_present && change.after_present && change.after_json.length <= 4000));
  assert.ok(removed.every(change => change.before_present && !change.after_present && change.before_json.length <= 4000));
  assert.equal(added.filter(change => change.path.includes('elements')).length, entry.geometry.elements.length);
});
