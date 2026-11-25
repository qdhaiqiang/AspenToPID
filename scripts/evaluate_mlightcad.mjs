// Local, opt-in DXF probe. Dependencies live in the supplied external directory.
// Usage: node scripts/evaluate_mlightcad.mjs <npm-prefix> <input.dxf> <output.dxf>
import { readFile, writeFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const [prefix, input, output] = process.argv.slice(2);
if (!prefix || !input || !output || resolve(input) === resolve(output)) {
  throw new Error('Usage: node scripts/evaluate_mlightcad.mjs <npm-prefix> <input.dxf> <new-output.dxf>');
}
const entry = resolve(prefix, 'node_modules/@mlightcad/data-model/lib/index.js');
const { AcDbDatabase } = await import(pathToFileURL(entry));
const source = await readFile(input);
const db = new AcDbDatabase();
await db.read(new Uint8Array(source), { readOnly: false });
const dxf = db.dxfOut();
await writeFile(output, dxf, { flag: 'wx' });
console.log(JSON.stringify({ inputBytes: source.length, outputBytes: dxf.length, output }));
