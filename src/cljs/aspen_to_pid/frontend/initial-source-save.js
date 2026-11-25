// Encode the exact imported bytes after UTF-8 drawing metadata; the server commits both atomically.
function encodeInitialSourceSave(metadata, bytes) {
  if (!(bytes instanceof ArrayBuffer) || bytes.byteLength === 0 || bytes.byteLength > 2 * 1024 * 1024) {
    throw new Error('首次输入文件字节无效，请重新导入。');
  }
  const head = new TextEncoder().encode(JSON.stringify(metadata));
  if (head.byteLength > 4 * 1024 * 1024) throw new Error('图纸数据超过 4 MB。');
  return {
    headers: {'Content-Type': 'application/octet-stream', 'X-Drawing-Metadata-Length': String(head.byteLength)},
    body: new Blob([head, bytes], {type: 'application/octet-stream'})
  };
}
module.exports = { encodeInitialSourceSave };
