/* 与浏览器共用布局器，确保 DXF 使用保存版本的节点坐标。 */
const { layoutDiagram } = require('../src/cljs/aspen_to_pid/frontend/diagram.js');
let input = '';
process.stdin.setEncoding('utf8');
process.stdin.on('data', chunk => { input += chunk; });
process.stdin.on('end', async () => {
  try {
    const s = JSON.parse(input);
    const graph = await layoutDiagram(s.case, s.symbols, s.mapping, s.positions, s.routes);
    process.stdout.write(JSON.stringify(graph));
  } catch (_) {
    process.stderr.write('layout failed');
    process.exitCode = 1;
  }
});
