import { copyFile, mkdir, readdir, readFile, writeFile } from 'node:fs/promises';

await mkdir('resources/public/fixtures', { recursive: true });
await mkdir('resources/public/vendor', { recursive: true });
await mkdir('resources/public/schema', { recursive: true });
for (const name of (await readdir('fixtures/synthetic')).filter(x => x.endsWith('.json'))) {
  await copyFile(`fixtures/synthetic/${name}`, `resources/public/fixtures/${name}`);
}
await copyFile('fixtures/project/t101-continuous.json', 'resources/public/fixtures/t101-continuous.json');
await copyFile('fixtures/project/t101-single-module.json', 'resources/public/fixtures/t101-single-module.json');
await copyFile('fixtures/project/t101-reference-preview.png', 'resources/public/fixtures/t101-reference-preview.png');
// Compile the independent customer reference drawing into the frontend. The
// source remains a separate, unreviewed batch reference, not the Aspen model.
const referenceBook = await readFile('fixtures/project/t101-reference-book.json', 'utf8');
JSON.parse(referenceBook);
await writeFile('src/cljs/aspen_to_pid/frontend/t101-reference-book.js',
  `// Generated from fixtures/project/t101-reference-book.json.\nmodule.exports = { fileText: ${JSON.stringify(referenceBook)} };\n`);
await copyFile('node_modules/antd/dist/reset.css', 'resources/public/vendor/antd-reset.css');
await copyFile('schema/aspen-result.schema.json', 'resources/public/schema/aspen-result.schema.json');
console.log('P0 静态资源已准备。');
