import test from 'node:test';
import assert from 'node:assert/strict';
import { webcrypto } from 'node:crypto';
import strict from '../src/cljs/aspen_to_pid/frontend/strict-json.js';
import loader from '../src/cljs/aspen_to_pid/frontend/input-loader.js';
import flowsheet from '../src/cljs/aspen_to_pid/frontend/aspen-flowsheet-import.js';
import legacy from '../src/cljs/aspen_to_pid/frontend/aspen-t101-import.js';
import reimport from '../src/cljs/aspen_to_pid/frontend/result-reimport.js';
if (!globalThis.crypto) globalThis.crypto = webcrypto;
const fakeFile = text => { const bytes = new TextEncoder().encode(text); return {size:bytes.byteLength,arrayBuffer:async()=>bytes.buffer}; };

test('拒绝同一对象重复字段，包含转义等价键和嵌套对象，报告行列', () => {
  for (const text of ['{"a":1,"a":2}', '{"a":1,"\\u0061":2}', '{"nested":[{"a":1,\r\n"a":2}]}']) {
    assert.throws(()=>strict.parseStrictJson(text),/重复字段 "a"（第 [12] 行，第 \d+ 列）/);
  }
  assert.throws(()=>strict.parseStrictJson('{"a":1,\r"a":2}'),/第 2 行，第 1 列/);
  assert.throws(()=>strict.parseStrictJson('{"x":1,"x":2} trailing'),SyntaxError);
});

test('不同对象的同名键、字符串标点、空键及深层结构保持原始值', () => {
  const text = '{"s":"a, \\\"x\\\": {}", "list":[{"a":1},{"a":2}],"":{"a":3}}';
  assert.deepEqual(strict.parseStrictJson(text),JSON.parse(text));
  const deep = '['.repeat(10000) + '0' + ']'.repeat(10000);
  assert.doesNotThrow(()=>strict.parseStrictJson(deep));
  assert.throws(()=>strict.parseStrictJson('{"\\ud83d\\ude00":1,"😀":2}'),/重复字段/);
});

test('首次导入、两种历史格式入口和浏览器重导入均拒绝重复键', async () => {
  const file = fakeFile('{"schema_version":"0.2.0", "schema_version":"0.1.0"}');
  for (const read of [()=>loader.readFile(file),()=>loader.readFile(file,true),()=>flowsheet.readInputFile(file),
    ()=>legacy.readT101File(file),()=>reimport.readFile(file,{}, {})]) {
    await assert.rejects(read,/重复字段 "schema_version"/);
  }
  const oversized = {size:1,arrayBuffer:async()=>new ArrayBuffer(2*1024*1024+1)};
  await assert.rejects(()=>flowsheet.readInputFile(oversized),/2 MB/);
  await assert.rejects(()=>legacy.readT101File(oversized),/2 MB/);
});

test('未配对代理项在键和值均被拒绝，中文与成对字符保留', async () => {
  for (const text of [String.raw`{"title":"\uD800"}`, String.raw`{"\uDC00":1}`,
    String.raw`{"a":"\uD800x"}`, String.raw`{"a":"\uDC00\uD800"}`]) {
    assert.throws(()=>strict.parseStrictJson(text),/未配对的 Unicode 代理项/);
    await assert.rejects(()=>loader.readFile(fakeFile(text)),/未配对的 Unicode 代理项/);
  }
  const valid = String.raw`{"中文":"设备 \uD83D\uDE00"}`;
  assert.deepEqual(strict.parseStrictJson(valid),{'中文':'设备 😀'});
});

test('溢出、非零下溢及不安全整数被拒绝，合法零和工况保留', async () => {
  for (const raw of ['1e309','-1e309','1e-9999','-1e-9999','9007199254740992','-9007199254740992']) {
    const text = `{\n"mass_flow_kg_h":${raw}}`;
    assert.throws(()=>strict.parseStrictJson(text),/数字超出安全表示范围（第 2 行/);
    await assert.rejects(()=>loader.readFile(fakeFile(text)),/数字超出安全表示范围/);
  }
  const valid = strict.parseStrictJson('{"zero":0e-9999,"negativeZero":-0,"subnormal":5e-324,"limit":1000000000000000,"normal":0.1}');
  assert.equal(valid.zero,0); assert.equal(valid.subnormal,5e-324); assert.equal(valid.normal,0.1);
  assert.equal(valid.limit,1000000000000000);
});
