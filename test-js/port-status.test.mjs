import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
const require = createRequire(import.meta.url);
const { portStatus } = require('../src/cljs/aspen_to_pid/frontend/port-status.js');

const model = { units: [{ id: 'u', ports: [{ id: 'out', direction: 'out' }, { id: 'in', direction: 'in' }] }],
  streams: [{ id: 'a', from: { unit_id: 'u', port_id: 'out' }, to: null }] };

test('connection hints respect direction and other streams without rejecting the current endpoint', () => {
  assert.equal(portStatus(model, 'from', 'a', 'u', 'out'), 'available');
  assert.equal(portStatus(model, 'from', 'b', 'u', 'out'), 'occupied');
  assert.equal(portStatus(model, 'to', 'a', 'u', 'out'), 'direction');
  assert.equal(portStatus(model, 'to', 'a', 'u', 'in'), 'available');
  assert.equal(portStatus(model, 'to', 'a', 'u', 'missing'), 'invalid');
});
