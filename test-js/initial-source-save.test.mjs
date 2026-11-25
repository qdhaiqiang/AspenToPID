import test from 'node:test';
import assert from 'node:assert/strict';
import encoder from '../src/cljs/aspen_to_pid/frontend/initial-source-save.js';

test('first save encodes UTF-8 metadata length and preserves exact source bytes', async () => {
  const source = Uint8Array.from([0xef, 0xbb, 0xbf, 123, 125]).buffer;
  const metadata = {name: '首次保存', input_source_pages: ['s1', 's2']};
  const request = encoder.encodeInitialSourceSave(metadata, source);
  const bytes = new Uint8Array(await request.body.arrayBuffer());
  const length = Number(request.headers['X-Drawing-Metadata-Length']);
  assert.deepEqual(JSON.parse(new TextDecoder().decode(bytes.subarray(0, length))), metadata);
  assert.deepEqual([...bytes.subarray(length)], [...new Uint8Array(source)]);
  assert.equal(request.headers['Content-Type'], 'application/octet-stream');
});

test('first save rejects missing and oversized input', () => {
  for (const source of [null, new ArrayBuffer(0), new ArrayBuffer(2 * 1024 * 1024 + 1)]) {
    assert.throws(() => encoder.encodeInitialSourceSave({}, source), /输入文件/);
  }
});
