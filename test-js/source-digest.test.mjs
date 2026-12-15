import test from 'node:test';
import assert from 'node:assert/strict';
import {createHash, webcrypto} from 'node:crypto';
import {readFile} from 'node:fs/promises';
import {sourceDigest} from '../src/cljs/aspen_to_pid/frontend/source-digest.js';
import loader from '../src/cljs/aspen_to_pid/frontend/input-loader.js';
import recovery from '../src/cljs/aspen_to_pid/frontend/draft-recovery.js';

function useCrypto(t, value) {
  const original = Object.getOwnPropertyDescriptor(globalThis, 'crypto');
  Object.defineProperty(globalThis, 'crypto', {configurable: true, value});
  t.after(() => {
    if (original) Object.defineProperty(globalThis, 'crypto', original);
    else delete globalThis.crypto;
  });
}

test('HTTP fallback matches native SHA-256 for original bytes, including the upload limit', async t => {
  useCrypto(t, {});
  for (const length of [0, 1, 55, 56, 64, 65, 2 * 1024 * 1024]) {
    const bytes = Uint8Array.from({length}, (_, i) => i % 256);
    assert.equal(await sourceDigest(bytes.buffer), createHash('sha256').update(bytes).digest('hex'));
  }
});

test('HTTP methanol import and local recovery agree on the source and reject altered bytes', async t => {
  useCrypto(t, {});
  const data = await readFile('fixtures/synthetic/continuous-methanol-water-demo.json');
  const {bytes, source, data: model} = await loader.readFile(new Blob([data]));
  assert.equal(source.sha256, createHash('sha256').update(data).digest('hex'));
  const payload = {bytes, source, snapshot: {case: model, input_source: source}};
  assert.equal(await recovery.verifyPayload(payload), payload);
  new Uint8Array(bytes)[0] ^= 1;
  await assert.rejects(recovery.verifyPayload(payload), /摘要不一致/);
});

test('native digest remains preferred and failures are not swallowed', async t => {
  const api = {subtle: webcrypto.subtle};
  useCrypto(t, api);
  const bytes = new TextEncoder().encode('甲醇水').buffer;
  assert.equal(await sourceDigest(bytes), createHash('sha256').update('甲醇水').digest('hex'));
  api.subtle = {digest: async () => { throw new Error('digest unavailable'); }};
  await assert.rejects(sourceDigest(bytes), /digest unavailable/);
});
