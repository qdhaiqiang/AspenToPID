#!/usr/bin/env node
// Convert the documented project interchange format; this does not parse APW/BKP.
import fs from 'node:fs';
import crypto from 'node:crypto';
import { createRequire } from 'node:module';
const require = createRequire(import.meta.url);
const { mapFlowsheet } = require('../src/cljs/aspen_to_pid/frontend/aspen-flowsheet-import.js');
const { createValidator, checkSyntheticBalanceDetails } = require('../src/cljs/aspen_to_pid/frontend/validation.js');
if (process.argv.length !== 4) { console.error('用法: node scripts/import-aspen-flowsheet.mjs 输入.json 输出.json'); process.exit(2); }
try {
  const raw = fs.readFileSync(process.argv[2]);
  if (raw.length > 2 * 1024 * 1024) throw new Error('JSON 文件不能超过 2 MB');
  const digest = crypto.createHash('sha256').update(raw).digest('hex');
  const data = mapFlowsheet(JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(raw)), digest);
  const validate = createValidator(JSON.parse(fs.readFileSync(new URL('../schema/aspen-result.schema.json', import.meta.url))));
  const result = validate(data);
  if (!result.valid) throw new Error(result.errors.join('；'));
  if (data.provenance.origin === 'synthetic') {
    const {errors, skipped} = checkSyntheticBalanceDetails(data);
    if (errors.length) throw new Error(errors.join('；'));
    if (skipped.length) console.warn(skipped.join('；'));
  }
  fs.writeFileSync(process.argv[3], JSON.stringify(data,null,2)+'\n', {flag:'wx'});
  console.log('已转换；请核对来源、端口、物性与图例。');
} catch(error) { console.error(`导入失败：${error.message}`); process.exit(1); }
