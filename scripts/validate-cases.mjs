import { readFile, readdir } from 'node:fs/promises';
import { createValidator, checkSyntheticBalance } from './case-validation.mjs';

const schema = JSON.parse(await readFile('schema/aspen-result.schema.json', 'utf8'));
const validate = createValidator(schema);
const files = (await readdir('fixtures/synthetic')).filter(f => f.endsWith('.json'));
if (!files.length) throw new Error('没有测试案例');
let failed = false;
for (const file of files) {
  const data = JSON.parse(await readFile(`fixtures/synthetic/${file}`, 'utf8'));
  // This fixture is a separate overlay format, not an Aspen result model.
  if (file === 't101-overlay.json' && data.schema === 'T101-PFD-RUN-OVERLAY-1.0') {
    console.log(`SKIP ${file} (映射数据，非案例)`);
    continue;
  }
  const result = validate(data);
  const errors = [...result.errors, ...(result.valid ? checkSyntheticBalance(data) : [])];
  console.log(`${errors.length ? 'FAIL' : 'PASS'} ${file}${errors.length ? `: ${errors.join('; ')}` : ''}`);
  failed ||= errors.length > 0;
}
if (failed) process.exitCode = 1;
