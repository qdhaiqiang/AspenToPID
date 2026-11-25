/* Display CAD baselines and edited polylines; this does not simulate X6 routing. */
function project(input) {
  const valid = points => Array.isArray(points) && points.length >= 2 && points.length <= 202 &&
    points.every(p => Array.isArray(p) && p.length === 2 && p.every(n => Number.isFinite(n) && Math.abs(n) <= 1e6));
  if (!input || !valid(input.baseline) || !valid(input.cad)) return null;
  const all = [...input.baseline, ...input.cad];
  const xs = all.map(p => p[0]), ys = all.map(p => -p[1]); // DXF Y is the reverse of SVG Y.
  const minX = Math.min(...xs), maxX = Math.max(...xs), minY = Math.min(...ys), maxY = Math.max(...ys);
  const spanX = maxX - minX, spanY = maxY - minY;
  if (spanX < 1e-9 && spanY < 1e-9) return null;
  const scale = Math.min(280 / (spanX || 1), 130 / (spanY || 1));
  const left = (300 - spanX * scale) / 2, top = (150 - spanY * scale) / 2;
  const path = points => points.map(([x,y]) => `${left + (x-minX)*scale},${top + (-y-minY)*scale}`).join(' ');
  return { baseline: path(input.baseline), cad: path(input.cad) };
}
module.exports = { project };
