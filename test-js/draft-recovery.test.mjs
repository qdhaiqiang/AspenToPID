import test from 'node:test';
import assert from 'node:assert/strict';
import {webcrypto, createHash} from 'node:crypto';
import recovery from '../src/cljs/aspen_to_pid/frontend/draft-recovery.js';

globalThis.crypto ??= webcrypto;
function payload() {
  const bytes = new TextEncoder().encode('\ufeff{"example":true}').buffer;
  const source = {sha256:createHash('sha256').update(Buffer.from(bytes)).digest('hex'), format:'contract-json', size_bytes:bytes.byteLength};
  return {bytes, source, snapshot:{case:{title:'synthetic'}, drawing_book:{sheets:[{snapshot:{input_source:source}}]}}};
}
test('recovery validates source bytes and binding before replacing the current draft', async () => {
  const valid=payload();
  assert.equal(await recovery.verifyPayload(valid), valid);
  const corrupt=payload(); new Uint8Array(corrupt.bytes)[3] ^= 1;
  await assert.rejects(() => recovery.verifyPayload(corrupt), /摘要不一致/);
  const changed=payload(); changed.snapshot.drawing_book.sheets[0].snapshot.input_source = {...changed.source, format:'flowsheet-json'};
  await assert.rejects(() => recovery.verifyPayload(changed), /没有与源文件匹配的图页/);
  await assert.rejects(() => recovery.verifyPayload({}), /缺少有效/);
  const wrongBase=payload(); wrongBase.base={id:'other',version:0,snapshot:{case:{}}};
  await assert.rejects(() => recovery.verifyPayload(wrongBase, 'expected'), /版本绑定无效/);
  wrongBase.base.version=1;
  assert.equal(await recovery.verifyPayload(wrongBase, 'expected'), wrongBase);
  const savedOnly={snapshot:{case:{title:'synthetic'}},base:{id:'existing',version:2,snapshot:{case:{}}}};
  assert.equal(await recovery.verifyPayload(savedOnly, 'local-id'), savedOnly);
  await assert.rejects(() => recovery.verifyPayload({...savedOnly, source:{}}), /缺少有效/);
});
test('reports unavailable browser storage', async () => {
  await assert.rejects(() => recovery.readAll(null), /无法使用本地草稿恢复/);
});
