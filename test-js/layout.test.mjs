import test from 'node:test';
import assert from 'node:assert/strict';
import { runLayout } from '../scripts/layout-poc.mjs';

test('ELK 为示例拓扑生成节点位置及每条边的路线', async () => {
  const graph = await runLayout();
  assert.equal(graph.children.length, 4);
  assert.ok(graph.children.every(node => Number.isFinite(node.x) && Number.isFinite(node.y)));
  assert.equal(graph.edges.length, 3);
  assert.ok(graph.edges.every(edge => edge.sections?.length));
});
