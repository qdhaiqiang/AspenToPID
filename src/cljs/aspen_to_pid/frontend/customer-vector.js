/* Validated, self-contained customer CAD graphics; no SVG markup is executed. */
const color = value => typeof value === 'string' && /^#[0-9a-f]{6}$/i.test(value);
const finite = (value, limit) => Number.isFinite(value) && Math.abs(value) <= limit;
const keys = (o, required, allowed = required) => o && typeof o === 'object' && !Array.isArray(o) &&
  required.every(k => Object.prototype.hasOwnProperty.call(o, k)) && Object.keys(o).every(k => allowed.includes(k));

function validCustomerVectorSnapshot(snapshot) {
  if (!keys(snapshot, ['schema_version', 'width', 'height', 'elements']) ||
      snapshot.schema_version !== 'customer-vector-v1' || snapshot.width !== 144 || snapshot.height !== 74 ||
      !Array.isArray(snapshot.elements) || snapshot.elements.length < 1 || snapshot.elements.length > 500) return false;
  return snapshot.elements.every(e => {
    if (e?.kind === 'path') return keys(e, ['kind','d','fill','stroke','source_color']) &&
      typeof e.d === 'string' && e.d.length > 0 && e.d.length <= 10000 && /^[MmLlHhVvCcSsQqTtAaZz0-9eE.,+\s-]+$/.test(e.d) &&
      ['none','ink','paper'].includes(e.fill) && ['none','ink'].includes(e.stroke) && color(e.source_color);
    if (e?.kind === 'text') return keys(e, ['kind','text','font_size','transform','source_color'],
      ['kind','text','font_size','transform','source_color','field','default']) &&
      typeof e.text === 'string' && e.text.length <= 200 && finite(e.font_size, 1000) && e.font_size > 0 &&
      Array.isArray(e.transform) && e.transform.length === 6 && e.transform.every(v => finite(v, 10000)) &&
      color(e.source_color) && (e.field === undefined || (typeof e.field === 'string' && e.field.length > 0 && e.field.length <= 200)) &&
      (e.default === undefined || (typeof e.default === 'string' && e.default.length <= 200));
    return false;
  });
}

function customerVectorPrimitives(snapshot, ink = '#173b57') {
  if (!validCustomerVectorSnapshot(snapshot)) throw new Error('客户图例矢量数据无效');
  return snapshot.elements.map(e => {
    // Preserve the source's red fail-position arrow while keeping pale CAD
    // layer colors legible on the white drawing. Original colors remain stored.
    const actualInk = e.source_color.toLowerCase() === '#ff0000' ? '#c32c2c' : ink;
    if (e.kind === 'path') return { tagName: 'path', attrs: {
      d: e.d, fill: e.fill === 'paper' ? '#ffffff' : e.fill === 'ink' ? actualInk : 'none',
      stroke: e.stroke === 'ink' ? actualInk : 'none', strokeWidth: 1.2, fillRule: 'evenodd', pointerEvents: 'none'
    }};
    return { tagName: 'text', attrs: { text: e.text, fontSize: e.font_size,
      transform: `matrix(${e.transform.join(' ')})`, fill: actualInk, fontFamily: 'Arial, sans-serif', pointerEvents: 'none' } };
  });
}

// Intersect an explicitly supplied diagram port with the rendered strokes.
// These are dashed drawing leads only: they do not establish a real nozzle,
// stream endpoint, or new connection. If there is no intersection, leave a
// gap for a person to resolve instead of guessing a connection location.
function customerVectorLeads(snapshot, ports) {
  if (!validCustomerVectorSnapshot(snapshot) || !Array.isArray(ports)) return '';
  const lines = [];
  for (const e of snapshot.elements) {
    if (e.kind !== 'path' || e.fill === 'paper' || !/^[MLQCZ0-9.,+\s-]+$/.test(e.d)) continue;
    const tokens = e.d.match(/[MLQCZ]|[-+]?(?:\d*\.\d+|\d+\.?\d*)/g) || [];
    let i = 0, command, current, start;
    const pair = () => [Number(tokens[i++]), Number(tokens[i++])];
    const add = p => { if (current && p.every(Number.isFinite)) lines.push([current,p]); current = p; };
    while (i < tokens.length) {
      if (/^[MLQCZ]$/.test(tokens[i])) command = tokens[i++]; else if (!command) break;
      if (command === 'Z') { if (start) add(start); command = null; continue; }
      const needed = command === 'C' ? 6 : command === 'Q' ? 4 : 2;
      if (i + needed > tokens.length || tokens.slice(i,i+needed).some(v => /^[MLQCZ]$/.test(v))) break;
      if (command === 'M') { current = pair(); start = current; command = 'L'; continue; }
      if (command === 'L') { add(pair()); continue; }
      const a = current, b = pair(), c = pair(), d = command === 'C' ? pair() : null;
      if (!a) break;
      for (let step=1; step<=24; step++) {
        const t=step/24, u=1-t;
        add(d ? [u*u*u*a[0]+3*u*u*t*b[0]+3*u*t*t*c[0]+t*t*t*d[0], u*u*u*a[1]+3*u*u*t*b[1]+3*u*t*t*c[1]+t*t*t*d[1]]
              : [u*u*a[0]+2*u*t*b[0]+t*t*c[0], u*u*a[1]+2*u*t*b[1]+t*t*c[1]]);
      }
    }
  }
  return ports.map(port => {
    const vertical = port.side === 'top' || port.side === 'bottom';
    const fixed = vertical ? 0 : 1, other = 1-fixed, at = vertical ? port.x : port.y, hits = [];
    for (const [a,b] of lines) {
      const delta=b[fixed]-a[fixed];
      if (Math.abs(delta)<1e-8) { if (Math.abs(at-a[fixed])<1e-8) hits.push(a[other],b[other]); continue; }
      const t=(at-a[fixed])/delta;
      if (t>=0 && t<=1) hits.push(a[other]+t*(b[other]-a[other]));
    }
    if (!hits.length) return '';
    const end=(port.side === 'right' || port.side === 'bottom') ? Math.max(...hits) : Math.min(...hits);
    return vertical ? `M ${port.x} ${port.y} L ${port.x} ${+end.toFixed(4)}` : `M ${port.x} ${port.y} L ${+end.toFixed(4)} ${port.y}`;
  }).filter(Boolean).join(' ');
}
module.exports = { validCustomerVectorSnapshot, customerVectorPrimitives, customerVectorLeads };
