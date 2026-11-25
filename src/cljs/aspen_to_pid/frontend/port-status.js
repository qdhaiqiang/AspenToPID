// Visual hints only: the authoritative connection validation remains in the model event.
function portStatus(model, side, selectedStream, unitId, portId) {
  const unit = model?.units?.find(item => item.id === unitId);
  const port = unit?.ports?.find(item => item.id === portId);
  if (!port || !['from', 'to'].includes(side)) return 'invalid';
  if (port.direction !== (side === 'from' ? 'out' : 'in')) return 'direction';
  const occupied = model.streams.some(stream => stream.id !== selectedStream &&
    [stream.from, stream.to].some(end => end?.unit_id === unitId && end?.port_id === portId));
  return occupied ? 'occupied' : 'available';
}

function paintPorts(graph, model, side, selectedStream) {
  if (!graph || !model) return;
  const colors = { available: '#168544', occupied: '#c0781a', direction: '#9aa5ad', invalid: '#9aa5ad' };
  for (const unit of model.units) {
    const node = graph.getCellById(`unit:${unit.id}`);
    if (!node) continue;
    for (const port of unit.ports) {
      const id = `port:${unit.id}:${port.id}`;
      const status = side ? portStatus(model, side, selectedStream, unit.id, port.id) : null;
      node.setPortProp(id, 'attrs/circle/stroke', status ? colors[status] : '#456b8d');
      node.setPortProp(id, 'attrs/circle/fill', status === 'available' ? '#d7f4e2' : '#fff');
      node.setPortProp(id, 'attrs/circle/r', status ? 6 : 3);
    }
  }
}

module.exports = { portStatus, paintPorts };
