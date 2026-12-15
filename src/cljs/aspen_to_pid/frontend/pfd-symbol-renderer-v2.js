/* Web presentation for pfd-symbol-v1 snapshots, version 2.
   Adds filled sub-paths (geometry.filled lists path indices to render solid);
   ports and leads are unchanged from version 1. Add a new version for further changes. */
const { specLabelText } = require('./spec-label.js');
function pathDataV2(paths) {
  return paths.map(points => 'M ' + points.map(p => p.join(' ')).join(' L ')).join(' ');
}
function filledIndices(engineering) {
  return new Set(Array.isArray(engineering.filled) ? engineering.filled : []);
}
function strokedPathV2(engineering) {
  const filled = filledIndices(engineering);
  return pathDataV2(engineering.paths.filter((_, i) => !filled.has(i)));
}
function filledPathV2(engineering) {
  const filled = filledIndices(engineering);
  return pathDataV2(engineering.paths.filter((_, i) => filled.has(i)).map(points => [...points, points[0]]));
}

function symbolPresentationV2(unit, symbol, engineering, portPositions) {
  const height = engineering.height || 200;
  const stroked = strokedPathV2(engineering);
  const filled = filledPathV2(engineering);
  const leads = portPositions.map(p => 'M ' + p.lead.map(point => point.join(' ')).join(' L ')).join(' ');
  const topPort = portPositions.some(p => p.side === 'top');
  const bottomPort = portPositions.some(p => p.side === 'bottom');
  const stroke = symbol.color.toLowerCase() === '#ffffff' ? '#173b57' : symbol.color;
  const markup = [{ tagName: 'rect', selector: 'body' }, { tagName: 'path', selector: 'symbol' }];
  if (filled) markup.push({ tagName: 'path', selector: 'symbolFill' });
  markup.push({ tagName: 'text', selector: 'tag' }, { tagName: 'text', selector: 'label' });
  const specLine = specLabelText(unit);
  return {
    shape: 'rect', label: specLine ? `${unit.name}\n${specLine}` : unit.name,
    markup,
    attrs: { body: { fill: 'transparent', stroke: 'transparent' },
      symbol: { d: `${stroked} ${leads}`, fill: 'none', stroke, strokeWidth: 1.6 },
      ...(filled ? { symbolFill: { d: filled, fill: stroke, stroke: 'none' } } : {}),
      tag: { text: unit.tag || '', fill: '#173b57', fontSize: 13, fontWeight: 'bold', refX: topPort ? 108 : '50%', refY: 14, textAnchor: 'middle' },
      label: { fill: '#173b57', fontSize: 12, refX: bottomPort ? 108 : '50%', refY: height - 14, textAnchor: 'middle', textVerticalAnchor: 'middle' } },
    ports: { groups: { engineering: { position: 'absolute', attrs: { circle: { r: 3, magnet: false, stroke: '#456b8d', fill: '#fff' } } } },
      items: portPositions.map(p => ({ id: p.id, group: 'engineering', args: { x: p.x, y: p.y } })) }
  };
}

module.exports = { symbolPresentationV2, strokedPathV2, filledPathV2 };
