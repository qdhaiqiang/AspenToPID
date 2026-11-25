// Operates on drawing coordinates only; never touches ports or process data.
function arrange(ids, positions, sizes, operation) {
  if (!Array.isArray(ids) || new Set(ids).size !== ids.length || ids.length < 2) throw new Error('请至少选择两台不同设备。');
  const nodes = ids.map(id => {
    const key = `unit:${id}`, position = positions[key], size = sizes[key];
    if (!position || !size || ![position.x, position.y, size.width, size.height].every(Number.isFinite))
      throw new Error('设备位置尚未测量，请等待画布完成布局。');
    return { key, ...position, ...size };
  });
  const result = {};
  if (operation === 'align-left' || operation === 'align-top') {
    const axis = operation === 'align-left' ? 'x' : 'y';
    const value = Math.min(...nodes.map(n => n[axis]));
    for (const n of nodes) result[n.key] = { x: axis === 'x' ? value : n.x, y: axis === 'y' ? value : n.y };
  } else if (operation === 'space-horizontal' || operation === 'space-vertical') {
    if (nodes.length < 3) throw new Error('等间距至少需要三台设备。');
    const horizontal = operation === 'space-horizontal';
    const axis = horizontal ? 'x' : 'y', dimension = horizontal ? 'width' : 'height';
    nodes.sort((a, b) => a[axis] - b[axis] || a.key.localeCompare(b.key));
    const start = nodes[0][axis], end = nodes.at(-1)[axis] + nodes.at(-1)[dimension];
    const gap = (end - start - nodes.reduce((sum, n) => sum + n[dimension], 0)) / (nodes.length - 1);
    if (gap < 0) throw new Error('所选设备当前跨度不足以无重叠等间距排列。');
    let position = start;
    for (const n of nodes) {
      result[n.key] = { x: horizontal ? position : n.x, y: horizontal ? n.y : position };
      position += n[dimension] + gap;
    }
  } else throw new Error('未知的排列操作。');
  return result;
}
module.exports = { arrange };
