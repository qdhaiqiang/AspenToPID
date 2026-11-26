import test from 'node:test';
import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import renderer from '../src/cljs/aspen_to_pid/frontend/pfd-symbol-renderer-v1.js';

test('固定图例显示规则保留轮廓、引线、文字和端口坐标', () => {
  const geometry = { height: 200, internalLabel: '内件待定', noteY: 100,
    paths: [[[40,40],[104,40],[104,160],[40,160],[40,40]]] };
  const unit = {name: '合成设备', tag: 'T-1'};
  const ports = [{id:'port:u:t', side:'top', x:72, y:0, lead:[[72,0],[72,20],[72,20],[72,40]]},
    {id:'port:u:b', side:'bottom', x:72, y:200, lead:[[72,200],[72,180],[72,180],[72,160]]}];
  const output = renderer.symbolPresentationV1(unit, {color:'#ffffff'}, geometry, ports);
  assert.equal(output.attrs.symbol.d, 'M 40 40 L 104 40 L 104 160 L 40 160 L 40 40 M 72 0 L 72 20 L 72 20 L 72 40 M 72 200 L 72 180 L 72 180 L 72 160');
  assert.equal(output.attrs.symbol.stroke, '#173b57');
  assert.equal(output.attrs.internalNote, undefined, '图面不再渲染内件待定等内部说明');
  assert.equal(output.attrs.tag.text, 'T-1');
  assert.equal(output.attrs.tag.refX, 108);
  assert.equal(output.attrs.label.refX, 108);
  assert.deepEqual(output.ports.items.map(p => p.args), [{x:72,y:0},{x:72,y:200}]);
  assert.deepEqual(output.markup.map(p => p.selector), ['body','symbol','tag','label']);
  const untagged = renderer.symbolPresentationV1({name:'合成设备'}, {color:'#ffffff'}, geometry, []);
  assert.equal(untagged.attrs.tag.text, '', '缺位号时图面不再显示位号待定');
});

test('版本 1 显示规则源码受摘要回归约束', async () => {
  const bytes = await readFile('src/cljs/aspen_to_pid/frontend/pfd-symbol-renderer-v1.js');
  assert.equal(createHash('sha256').update(bytes).digest('hex'), '61f54aa663fb8282e91b74b69080eb8e7385d801e4d4bbf3792b7a2ef267a10d');
});
