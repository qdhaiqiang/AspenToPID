import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import portGeometry from '../src/cljs/aspen_to_pid/frontend/pfd-port-geometry-v1.js';

test('固定图例的四个方位端口按版本 1 与轮廓相接', () => {
  const geometry = { height: 200, left: 40, right: 104, portMinY: 40, portMaxY: 160,
    paths: [[[40, 40], [104, 40], [104, 160], [40, 160], [40, 40]]] };
  const unit = { id: 'u', ports: [
    { id: 'l', direction: 'in', side: 'left', offset: 0.5 },
    { id: 'r', direction: 'out', side: 'right', offset: 0.5 },
    { id: 't', direction: 'out', side: 'top', offset: 0.5 },
    { id: 'b', direction: 'out', side: 'bottom', offset: 0.5 }
  ] };
  const ports = portGeometry.portGeometryV1(unit, geometry);
  assert.deepEqual(ports.map(p => [p.id, p.side, p.x, p.y, p.endX, p.endY]), [
    ['port:u:l', 'left', 0, 100, 40, 100], ['port:u:r', 'right', 144, 100, 104, 100],
    ['port:u:t', 'top', 72, 0, 72, 40], ['port:u:b', 'bottom', 72, 200, 72, 160]
  ]);
  assert.deepEqual(ports[0].lead, [[0,100],[24,100],[24,100],[40,100]]);
  assert.deepEqual(ports[2].lead, [[72,0],[72,20],[72,20],[72,40]]);
});

test('版本 1 算法源码固定，行为变化必须新增版本', async () => {
  const bytes = await readFile('src/cljs/aspen_to_pid/frontend/pfd-port-geometry-v1.js');
  assert.equal(createHash('sha256').update(bytes).digest('hex'), '18afadaaa5cd4d129f3763937d8d72ee26f89260c686284f20aa7e1a11c2bece');
});
