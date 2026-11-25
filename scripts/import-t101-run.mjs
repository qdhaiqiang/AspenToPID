// 限定旧项目 T101CONT 单块记录；必须显式确认采用其代码定义的端口映射。
import { readFile, writeFile } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import { createValidator } from './case-validation.mjs';
import importer from '../src/cljs/aspen_to_pid/frontend/aspen-t101-import.js';

const [source, output, acknowledgement] = process.argv.slice(2);
if (!source || !output || acknowledgement !== '--confirm-t101cont-mapping') {
  console.error('用法：node scripts/import-t101-run.mjs 原始运行.json 输出.json --confirm-t101cont-mapping');
  process.exit(2);
}
try {
  const bytes = await readFile(source);
  if (bytes.length > 2 * 1024 * 1024) throw new Error('输入文件超过 2 MB');
  const digest = createHash('sha256').update(bytes).digest('hex');
  const model = importer.mapT101(JSON.parse(bytes.toString('utf8')), digest);
  const schema = JSON.parse(await readFile(new URL('../schema/aspen-result.schema.json', import.meta.url), 'utf8'));
  const result = createValidator(schema)(model);
  if (!result.valid) throw new Error(`转换结果不符合契约：${result.errors.join('；')}`);
  await writeFile(output, JSON.stringify(model, null, 2) + '\n', { flag: 'wx' });
  console.log(`已生成单块映射：${output}\n来源 sha256:${digest}\n历史校验状态未重新验证；设备接管与工艺图须工程师复核。`);
} catch (error) { console.error(`未导入：${error.message}`); process.exit(1); }
