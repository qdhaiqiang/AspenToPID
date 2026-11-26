// 为已生成的 T101 连续候选 fixture 补登自动编号位号；与 expandSingle 使用同一逻辑。
import { readFile, writeFile } from 'node:fs/promises';
import candidate from '../src/cljs/aspen_to_pid/frontend/continuous-candidate.js';

const path = 'fixtures/project/t101-continuous.json';
const model = JSON.parse(await readFile(path, 'utf8'));
candidate.assignCandidateTags(model.units, model.streams);
await writeFile(path, JSON.stringify(model, null, 2) + '\n');
console.log(`已更新 ${path}：${model.units.filter(u => u.tag).length} 台设备、${model.streams.filter(s => s.tag).length} 条物流获得位号`);
