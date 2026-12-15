// Hash original file bytes locally, including on origins without Web Crypto's SubtleCrypto.
async function sourceDigest(bytes) {
  const subtle = globalThis.crypto?.subtle;
  const hash = subtle
    ? new Uint8Array(await subtle.digest('SHA-256', bytes))
    : require('@noble/hashes/sha2').sha256(new Uint8Array(bytes));
  return Array.from(hash, byte => byte.toString(16).padStart(2, '0')).join('');
}

module.exports = { sourceDigest };
