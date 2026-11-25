import test from 'node:test';
import assert from 'node:assert/strict';
import bookFile from '../src/cljs/aspen_to_pid/frontend/book-file.js';

test('图册文件将原始字节交给服务端，拒绝非法 UTF-8 或重复字段', async () => {
  for (const bytes of [new Uint8Array([123,34,120,34,58,34,255,34,125]),
    new TextEncoder().encode('{"a":1,"a":2}')]) {
    let actual;
    const file = {size:bytes.length,arrayBuffer:async()=>bytes.buffer};
    const send = async (url, options) => {
      actual = {url, options, bytes:new Uint8Array(options.body)};
      return {ok:false,json:async()=>({error:{message:'服务端拒绝原始文件'}})};
    };
    await assert.rejects(()=>bookFile.validateBookFile(file,send),/服务端拒绝原始文件/);
    assert.deepEqual(actual.bytes,bytes);
    assert.equal(actual.url,'/api/drawing-book/validate?branch_model=1');
    assert.equal(actual.options.headers['Content-Type'],'application/json');
  }
});

test('检查实际字节数，成功时返回校验结果，失败不返回图册', async () => {
  const bytes = new TextEncoder().encode('{"中文":1}');
  const file = {size:bytes.length,arrayBuffer:async()=>bytes.buffer};
  assert.deepEqual(await bookFile.validateBookFile(file,async()=>({ok:true,json:async()=>({book:{id:'s'}})})),{book:{id:'s'}});
  let sent=false;
  await assert.rejects(()=>bookFile.validateBookFile({size:1,arrayBuffer:async()=>new ArrayBuffer(4*1024*1024+1)},async()=>{sent=true;}),/4 MB/);
  assert.equal(sent,false);
  await assert.rejects(()=>bookFile.validateBookFile(file,async()=>{throw new Error('offline')}),/读取或校验失败/);
});
