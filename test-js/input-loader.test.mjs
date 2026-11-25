import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import loader from '../src/cljs/aspen_to_pid/frontend/input-loader.js';

test('records the hash of exact imported bytes without changing original provenance', async () => {
  const bytes=await readFile('fixtures/synthetic/continuous-methanol-water-demo.json');
  const file={size:bytes.length,arrayBuffer:async()=>bytes.buffer.slice(bytes.byteOffset,bytes.byteOffset+bytes.byteLength)};
  const result=await loader.readFile(file);
  assert.equal(result.source.sha256,createHash('sha256').update(bytes).digest('hex'));
  assert.equal(result.source.size_bytes,bytes.length);
  assert.deepEqual(Buffer.from(result.bytes), bytes);
  assert.equal(result.source.format,'contract-json');
  assert.deepEqual(result.data.provenance,JSON.parse(bytes.toString('utf8')).provenance);
  assert.equal(Object.hasOwn(result.source,'filename'),false);
});
test('uses the same digest for structured-flow mapping and rejects oversized input', async () => {
  const bytes=await readFile('fixtures/import/synthetic-flowsheet.json');
  const file={size:bytes.length,arrayBuffer:async()=>bytes.buffer.slice(bytes.byteOffset,bytes.byteOffset+bytes.byteLength)};
  const result=await loader.readFile(file);
  assert.equal(result.source.format,'flowsheet-json');
  assert.match(result.data.provenance.source_reference,new RegExp(result.source.sha256));
  await assert.rejects(()=>loader.readFile({size:3*1024*1024}),/2 MB/);
  await assert.rejects(()=>loader.readFile({size:1,arrayBuffer:async()=>new ArrayBuffer(2*1024*1024+1)}),/2 MB/);
});
test('UTF-8 BOM 被识别但摘要仍覆盖原始字节', async () => {
  const source=await readFile('fixtures/synthetic/continuous-methanol-water-demo.json');
  const bytes=Buffer.concat([Buffer.from([0xef,0xbb,0xbf]),source]);
  const file={size:bytes.length,arrayBuffer:async()=>bytes.buffer.slice(bytes.byteOffset,bytes.byteOffset+bytes.byteLength)};
  const result=await loader.readFile(file);
  assert.equal(result.source.sha256,createHash('sha256').update(bytes).digest('hex'));
  assert.equal(result.source.size_bytes,bytes.length);
  assert.equal(result.data.case_id,JSON.parse(source.toString('utf8')).case_id);
});
