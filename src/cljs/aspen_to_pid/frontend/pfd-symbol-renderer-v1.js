/* Web presentation for pfd-symbol-v1 snapshots. Add a new version for changes. */
function symbolPathV1(engineering) {
  return engineering.paths.map(points => 'M ' + points.map(p => p.join(' ')).join(' L ')).join(' ');
}

function symbolPresentationV1(unit, symbol, engineering, portPositions) {
  const height = engineering.height || 200;
  const paths = symbolPathV1(engineering);
  const leads = portPositions.map(p => 'M ' + p.lead.map(point => point.join(' ')).join(' L ')).join(' ');
  const topPort = portPositions.some(p => p.side === 'top');
  const bottomPort = portPositions.some(p => p.side === 'bottom');
  return {
    shape: 'rect', label: unit.name,
    markup: [{ tagName: 'rect', selector: 'body' }, { tagName: 'path', selector: 'symbol' },
      ...(engineering.internalLabel ? [{ tagName: 'text', selector: 'internalNote' }] : []),
      { tagName: 'text', selector: 'tag' }, { tagName: 'text', selector: 'label' }],
    attrs: { body: { fill: 'transparent', stroke: 'transparent' },
      symbol: { d: `${paths} ${leads}`, fill: 'none', stroke: symbol.color.toLowerCase() === '#ffffff' ? '#173b57' : symbol.color, strokeWidth: 1.6 },
      ...(engineering.internalLabel ? { internalNote: { text: engineering.internalLabel, fill: '#586f80', fontSize: engineering.noteFontSize || 15,
        refX: 72, refY: engineering.noteY ?? 225, textAnchor: 'middle', textVerticalAnchor: 'middle' } } : {}),
      tag: { text: unit.tag || '位号待定', fill: '#173b57', fontSize: 13, fontWeight: 'bold', refX: topPort ? 108 : '50%', refY: 14, textAnchor: 'middle' },
      label: { fill: '#173b57', fontSize: 12, refX: bottomPort ? 108 : '50%', refY: height - 14, textAnchor: 'middle', textVerticalAnchor: 'middle' } },
    ports: { groups: { engineering: { position: 'absolute', attrs: { circle: { r: 3, magnet: false, stroke: '#456b8d', fill: '#fff' } } } },
      items: portPositions.map(p => ({ id: p.id, group: 'engineering', args: { x: p.x, y: p.y } })) }
  };
}

module.exports = { symbolPathV1, symbolPresentationV1 };
