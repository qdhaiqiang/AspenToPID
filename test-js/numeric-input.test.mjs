import {test} from 'node:test';
import assert from 'node:assert/strict';
import numbers from '../src/cljs/aspen_to_pid/frontend/numeric-input.js';

test('可选数值区分待定、显式零、可表示极小数和非零下溢',()=>{
  assert.equal(numbers.parseOptionalNumber(' '),null);
  for(const raw of ['0','-0','0e-999','5e-324','1e-6','298.15'])
    assert.equal(numbers.parseOptionalNumber(raw),Number(raw));
  for(const raw of ['1e-999','-1e-999','1e309','9007199254740993','0x10','garbage'])
    assert.ok(Number.isNaN(numbers.parseOptionalNumber(raw)),raw);
});
