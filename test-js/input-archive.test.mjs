import test from 'node:test';
import assert from 'node:assert/strict';
import archive from '../src/cljs/aspen_to_pid/frontend/input-archive.js';

test('归档请求发送原始字节并显示服务端结果与错误', async () => {
  const bytes = new Uint8Array([239,187,191,123,125]);
  const file = {size:bytes.length,arrayBuffer:async()=>bytes.buffer};
  let observed;
  const data = await archive.uploadInputSource('/target',file,async(url,options)=>{
    observed={url,options};return {ok:true,json:async()=>({source_sha256:'abc'})};
  });
  assert.equal(data.source_sha256,'abc');
  assert.equal(observed.options.headers['Content-Type'],'application/octet-stream');
  assert.deepEqual(new Uint8Array(observed.options.body),bytes);
  await assert.rejects(()=>archive.uploadInputSource('/target',file,async()=>({ok:false,json:async()=>({error:{message:'摘要不匹配'}})})),/摘要不匹配/);
});

test('读取大小超限或服务不可用时不伪称归档成功', async () => {
  let sent = false;
  await assert.rejects(()=>archive.uploadInputSource('/target',{size:1,arrayBuffer:async()=>new ArrayBuffer(2*1024*1024+1)},async()=>{sent=true;}),/2 MB/);
  assert.equal(sent,false);
  await assert.rejects(()=>archive.uploadInputSource('/target',{size:2,arrayBuffer:async()=>new ArrayBuffer(2)},async()=>{throw Error('offline')}),/无法连接服务端/);
});
