/* Parse first using the native grammar, then reject duplicate object keys.
 * The iterative scan handles deep input without recursive stack growth. */
function isWellFormedUnicode(value) {
  for (let i = 0; i < value.length; i++) {
    const code = value.charCodeAt(i);
    if (code >= 0xd800 && code <= 0xdbff) {
      const next = value.charCodeAt(++i);
      if (!(next >= 0xdc00 && next <= 0xdfff)) return false;
    } else if (code >= 0xdc00 && code <= 0xdfff) return false;
  }
  return true;
}

function location(text, start) {
  const before = text.slice(0, start), line = before.split(/\r\n|\r|\n/).length;
  const column = start - Math.max(before.lastIndexOf('\n'), before.lastIndexOf('\r'));
  return `第 ${line} 行，第 ${column} 列`;
}

function parseStrictJson(text) {
  const result = JSON.parse(text);
  const stack = [];
  const numberPattern = /-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?/y;
  for (let i = 0; i < text.length; i++) {
    const ch = text[i];
    if (ch === '"') {
      const start = i++;
      while (i < text.length && text[i] !== '"') {
        if (text[i] === '\\') i++;
        i++;
      }
      const decoded = JSON.parse(text.slice(start, i + 1));
      if (!isWellFormedUnicode(decoded)) {
        throw new Error(`JSON 字符串包含未配对的 Unicode 代理项（${location(text, start)}）`);
      }
      const top = stack[stack.length - 1];
      if (top?.object && top.expectKey) {
        const key = decoded;
        if (top.keys.has(key)) {
          const shown = key.length > 100 ? key.slice(0, 100) + '…' : key;
          throw new Error(`JSON 重复字段 ${JSON.stringify(shown)}（${location(text, start)}）`);
        }
        top.keys.add(key); top.expectKey = false;
      }
    } else if (ch === '{') {
      stack.push({ object: true, expectKey: true, keys: new Set() });
    } else if (ch === '[') {
      stack.push({ object: false });
    } else if (ch === '}' || ch === ']') {
      stack.pop();
    } else if (ch === ',' && stack[stack.length - 1]?.object) {
      stack[stack.length - 1].expectKey = true;
    } else if (ch === '-' || (ch >= '0' && ch <= '9')) {
      numberPattern.lastIndex = i;
      const raw = numberPattern.exec(text)[0];
      const value = Number(raw), nonzero = /[1-9]/.test(raw.split(/[eE]/, 1)[0]);
      if (!Number.isFinite(value) || (value === 0 && nonzero) || (Number.isInteger(value) && !Number.isSafeInteger(value))) {
        throw new Error(`JSON 数字超出安全表示范围（${location(text, i)}）`);
      }
      i += raw.length - 1;
    }
  }
  return result;
}
module.exports = { parseStrictJson };
