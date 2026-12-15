// 前后端由同一份 JSON 规则生成，构建时同步浏览器模块。
import {readFile, writeFile} from 'node:fs/promises';
const source = new URL('../resources/knowledge/distillation-rules-v1.json', import.meta.url);
const output = new URL('../src/cljs/aspen_to_pid/frontend/distillation-rules-v1.js', import.meta.url);
const pack = JSON.parse(await readFile(source, 'utf8'));
await writeFile(output, `/* 由 resources/knowledge/distillation-rules-v1.json 生成；请修改源文件。 */\nmodule.exports = ${JSON.stringify(pack, null, 2)};\n`);
