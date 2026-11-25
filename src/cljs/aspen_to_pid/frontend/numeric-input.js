// Parse an optional decimal without converting a non-zero input to zero.
function parseOptionalNumber(value) {
  if (typeof value !== 'string') return NaN;
  const text = value.trim();
  if (!text) return null;
  if (!/^[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?$/.test(text)) return NaN;
  const number = Number(text), nonzero = /[1-9]/.test(text.split(/[eE]/, 1)[0]);
  if (!Number.isFinite(number) || (number === 0 && nonzero) ||
      (Number.isInteger(number) && !Number.isSafeInteger(number))) return NaN;
  return number;
}
module.exports = { parseOptionalNumber };
