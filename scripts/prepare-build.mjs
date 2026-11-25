// Keep the browser schema and symbol fingerprints in sync with source.
await import('./prepare-assets.mjs');
const { writeRendererFingerprint } = await import('./generate-symbol-fingerprint.mjs');
await writeRendererFingerprint();
