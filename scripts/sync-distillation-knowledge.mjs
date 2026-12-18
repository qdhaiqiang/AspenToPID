// 前后端由同一份 JSON 规则生成，构建时同步浏览器模块。
import {readFile, writeFile} from 'node:fs/promises';
const source = new URL('../resources/knowledge/distillation-rules-v1.json', import.meta.url);
const output = new URL('../src/cljs/aspen_to_pid/frontend/distillation-rules-v1.js', import.meta.url);
const pack = JSON.parse(await readFile(source, 'utf8'));
await writeFile(output, `/* 由 resources/knowledge/distillation-rules-v1.json 生成；请修改源文件。 */\nmodule.exports = ${JSON.stringify(pack, null, 2)};\n`);

// 仅构建时读取内置的结构化候选定义。用户维护的文字不能执行或改接管线。
const engineering = JSON.parse(await readFile(new URL('../resources/knowledge/engineering-v1.json', import.meta.url), 'utf8'));
const signals = Object.fromEntries(engineering.entries.filter(e=>e.signal).map(e=>[e.id,e.signal]));
const trips = engineering.entries.filter(e=>e.trip).map(e=>e.trip);
await writeFile(new URL('../src/cljs/aspen_to_pid/frontend/distillation-templates.js', import.meta.url),
  '/* 由 resources/knowledge/engineering-v1.json 生成。 */\nmodule.exports = '+JSON.stringify({signals,trips},null,2)+';\n');
