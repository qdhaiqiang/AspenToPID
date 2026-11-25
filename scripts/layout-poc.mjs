import ELK from 'elkjs/lib/elk.bundled.js';

// 此布局只验证正交图布局算法可运行，不作为工程图布置规则。
export async function runLayout() {
  const elk = new ELK();
  return elk.layout({
    id: 'p0',
    layoutOptions: {
      'elk.algorithm': 'layered',
      'elk.direction': 'RIGHT',
      'elk.edgeRouting': 'ORTHOGONAL',
      'elk.spacing.nodeNode': '50'
    },
    children: [
      { id: 'feed', width: 100, height: 60 },
      { id: 'column', width: 100, height: 80 },
      { id: 'top', width: 100, height: 60 },
      { id: 'bottom', width: 100, height: 60 }
    ],
    edges: [
      { id: 'feed-line', sources: ['feed'], targets: ['column'] },
      { id: 'top-line', sources: ['column'], targets: ['top'] },
      { id: 'bottom-line', sources: ['column'], targets: ['bottom'] }
    ]
  });
}

if (process.argv[1]?.endsWith('layout-poc.mjs')) {
  const layout = await runLayout();
  const edges = layout.edges.filter(e => e.sections?.length).length;
  if (layout.children.length !== 4 || edges !== 3) throw new Error('布局结果缺失节点或连线');
  console.log(`PASS: ELK 输出 ${layout.children.length} 个节点和 ${edges} 条正交连接；未验证工程布局规范。`);
}
