// Hash the same bytes that are decoded and mapped, without retaining the user's filename.
const { parseStrictJson } = require('./strict-json.js');
const flowsheet = require('./aspen-flowsheet-import.js');
const continuousCandidate = require('./continuous-candidate.js');

async function readFile(file, legacyMode = false) {
  if (!file || file.size > 2 * 1024 * 1024) throw new Error('JSON 文件不能超过 2 MB');
  if (!globalThis.crypto?.subtle) throw new Error('浏览器无法计算源文件 SHA-256，请通过 HTTPS 或 localhost 访问应用');
  const bytes = await file.arrayBuffer();
  if (bytes.byteLength > 2 * 1024 * 1024) throw new Error('JSON 文件不能超过 2 MB');
  const digest = [...new Uint8Array(await globalThis.crypto.subtle.digest('SHA-256',bytes))]
    .map(value => value.toString(16).padStart(2,'0')).join('');
  const raw = parseStrictJson(new TextDecoder('utf-8',{fatal:true}).decode(bytes));
  const format = legacyMode ? 'legacy-t101-json' : raw?.format === 'aspen-flowsheet-export/v1' ? 'flowsheet-json' : 'contract-json';
  const data = legacyMode ? continuousCandidate.buildCandidate(raw,digest) : format === 'flowsheet-json' ? flowsheet.mapFlowsheet(raw,digest) : raw;
  return {data,source:{sha256:digest,format,size_bytes:bytes.byteLength},bytes};
}
module.exports = { readFile };
