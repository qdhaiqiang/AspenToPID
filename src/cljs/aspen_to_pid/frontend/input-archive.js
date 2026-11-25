async function uploadInputSource(url, file, send = globalThis.fetch) {
  const limit = 2 * 1024 * 1024;
  if (!file || file.size > limit) throw new Error('输入文件不能超过 2 MB。');
  let bytes;
  try { bytes = await file.arrayBuffer(); }
  catch (_) { throw new Error('输入文件读取失败。'); }
  if (bytes.byteLength > limit) throw new Error('输入文件不能超过 2 MB。');
  let response, data;
  try {
    response = await send(url, { method:'POST', headers:{'Content-Type':'application/octet-stream'}, body:bytes });
    data = await response.json();
  } catch (_) { throw new Error('无法连接服务端或读取归档结果。'); }
  if (!response.ok) throw new Error(data?.error?.message || '输入文件归档失败。');
  return data;
}
module.exports = { uploadInputSource };
