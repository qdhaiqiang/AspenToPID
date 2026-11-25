import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import experiment from '../scripts/poc-x6-route.cjs';

const graph = JSON.parse(await readFile('test-js/fixtures/synthetic-x6-route-graph.json', 'utf8'));
const plain = value => JSON.parse(JSON.stringify(value));

test('实验复算合成图 9 条物流的浏览器中间路由点', () => {
  const routes = plain(experiment.probe(graph));
  assert.deepEqual(routes, [
    {id:'stream:feed',route:[{x:470,y:597},{x:470,y:595}]},
    {id:'stream:overhead',route:[]},
    {id:'stream:condensate',route:[{x:910,y:180},{x:910,y:200}]},
    {id:'stream:distillate',route:[]},
    {id:'stream:reflux-in',route:[]},
    {id:'stream:reflux',route:[{x:670,y:490},{x:670,y:501}]},
    {id:'stream:bottom-draw',route:[{x:572,y:860},{x:390,y:860},{x:390,y:840}]},
    {id:'stream:boilup',route:[{x:292,y:670},{x:470,y:670},{x:470,y:712.5}]},
    {id:'stream:bottoms',route:[{x:292,y:951}]}
  ]);
});

test('实验复算浏览器中人工双折点的中间路由点', () => {
  const changed = structuredClone(graph);
  changed.edges.find(edge => edge.id === 'stream:feed').vertices = [{x:380,y:530},{x:430,y:550}];
  const feed = plain(experiment.probe(changed)).find(edge => edge.id === 'stream:feed');
  assert.deepEqual(feed.route, [{x:380,y:597},{x:380,y:530},{x:430,y:530},
    {x:430,y:550},{x:470,y:550},{x:470,y:595}]);
});

test('实验复算合成圆形端口及矩形边界的浏览器端点', () => {
  const lines = plain(experiment.probeCenterlines(graph));
  assert.deepEqual(lines.map(line => [line.id, line.sourcePoint, line.targetPoint]), [
    ['stream:feed',{x:305,y:597},{x:497,y:595}],
    ['stream:overhead',{x:572,y:357},{x:572,y:283}],
    ['stream:condensate',{x:647,y:180},{x:937,y:200}],
    ['stream:distillate',{x:1087,y:200},{x:1249,y:200}],
    ['stream:reflux-in',{x:1012,y:303},{x:1012,y:387}],
    ['stream:reflux',{x:937,y:490},{x:647,y:501}],
    ['stream:bottom-draw',{x:572,y:833},{x:367,y:840}],
    ['stream:boilup',{x:292,y:687},{x:497,y:712.5}],
    ['stream:bottoms',{x:292,y:893},{x:1039,y:951}]
  ]);
  const changed = structuredClone(graph);
  changed.edges.find(e => e.id === 'stream:feed').vertices = [{x:380,y:530},{x:430,y:550}];
  const feed = plain(experiment.probeCenterlines(changed)).find(e => e.id === 'stream:feed');
  assert.deepEqual(feed.sourcePoint, {x:305,y:597});
  assert.deepEqual(feed.targetPoint, {x:497,y:595});
});

test('实验不猜测未知边界和无效端口', () => {
  const changed = structuredClone(graph);
  changed.nodes.find(n => n.id === 'boundary:in:feed').shape = 'ellipse';
  assert.throws(() => experiment.probeCenterlines(changed), /unsupported boundary/);
  const unknown = structuredClone(graph);
  unknown.edges.find(e => e.id === 'stream:feed').target.port = 'port:unknown';
  assert.throws(() => experiment.probeCenterlines(unknown));
});
