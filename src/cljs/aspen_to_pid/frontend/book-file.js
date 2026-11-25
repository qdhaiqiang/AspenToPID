// Send the original bytes: File.text() would replace malformed UTF-8 before
// the server can reject it and would change the meaning of the source file.
async function validateBookFile(file, send = globalThis.fetch) {
  const limit = 4 * 1024 * 1024;
  if (!file || file.size > limit) throw new Error('图册文件不能超过 4 MB。');
  let bytes;
  try { bytes = await file.arrayBuffer(); }
  catch (_) { throw new Error('图册读取失败。'); }
  if (bytes.byteLength > limit) throw new Error('图册文件不能超过 4 MB。');
  let response, data;
  try {
    response = await send('/api/drawing-book/validate?branch_model=1', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: bytes
    });
    data = await response.json();
  } catch (_) { throw new Error('图册读取或校验失败。'); }
  if (!response.ok) throw new Error(data?.error?.message || '图册校验失败');
  return data;
}
module.exports = { validateBookFile };
