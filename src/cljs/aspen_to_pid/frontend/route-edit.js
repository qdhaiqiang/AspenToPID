// Match the drawing snapshot's finite-coordinate and stream-ID constraints.
function validRoute(model, id, vertices) {
  return !!model?.streams?.some(stream => `stream:${stream.id}` === id) &&
    Array.isArray(vertices) && vertices.length <= 1000 && vertices.every(point =>
      point && Object.keys(point).sort().join(',') === 'x,y' &&
      [point.x, point.y].every(value => Number.isFinite(value) && Math.abs(value) <= 1000000));
}
module.exports = { validRoute };
