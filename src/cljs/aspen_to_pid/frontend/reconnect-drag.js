// Dragging produces only a port-selection draft; engineering changes remain in the model events.
function nearestPort(ports, x, y, radius = 16) {
  const matches = ports.map(port => ({ port, distance: Math.hypot(port.x - x, port.y - y) }))
    .filter(item => Number.isFinite(item.distance) && item.distance <= radius)
    .sort((a, b) => a.distance - b.distance);
  if (!matches.length || (matches[1] && matches[1].distance - matches[0].distance < 2)) return null;
  return matches[0].port;
}

function install(graph, container, callbacks) {
  let selected = null, enabled = false, dragging = null, frame = null;
  const overlay = document.createElement('div');
  overlay.className = 'reconnect-overlay';
  const line = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  line.setAttribute('class', 'reconnect-preview');
  line.innerHTML = '<line />';
  overlay.appendChild(line);
  const handles = {};
  for (const side of ['from', 'to']) {
    const button = document.createElement('button');
    button.type = 'button';
    button.className = 'reconnect-handle';
    button.dataset.reconnectSide = side;
    button.setAttribute('aria-label', side === 'from' ? '拖动物流出口端点' : '拖动物流入口端点');
    button.title = '拖到设备端口，松开后检查并确认连接';
    button.hidden = true;
    button.addEventListener('pointerdown', event => start(event, side));
    overlay.appendChild(button);
    handles[side] = button;
  }
  container.appendChild(overlay);

  function point(side) {
    const edge = selected && graph.getCellById(selected);
    const view = edge && graph.findViewByCell(edge);
    const local = view && (side === 'from' ? view.sourcePoint : view.targetPoint);
    if (!local) return null;
    const screen = graph.localToClient(local);
    return Number.isFinite(screen.x) && Number.isFinite(screen.y) ? screen : null;
  }
  function refresh() {
    frame = null;
    const rect = container.getBoundingClientRect();
    for (const side of ['from', 'to']) {
      const p = enabled && point(side);
      const visible = p && p.x >= rect.left && p.x <= rect.right && p.y >= rect.top && p.y <= rect.bottom;
      handles[side].hidden = !visible;
      if (visible) {
        handles[side].style.left = `${p.x - rect.left}px`;
        handles[side].style.top = `${p.y - rect.top}px`;
      }
    }
  }
  function schedule() { if (frame === null) frame = requestAnimationFrame(refresh); }
  function preview(x, y) {
    const rect = container.getBoundingClientRect();
    const fixed = point(dragging.side === 'from' ? 'to' : 'from');
    if (!fixed) return;
    const segment = line.firstChild;
    segment.setAttribute('x1', fixed.x - rect.left); segment.setAttribute('y1', fixed.y - rect.top);
    segment.setAttribute('x2', x - rect.left); segment.setAttribute('y2', y - rect.top);
    line.classList.add('active');
  }
  function finish(cancel, event) {
    if (!dragging) return;
    const current = dragging;
    dragging = null;
    line.classList.remove('active');
    window.removeEventListener('pointermove', move, true);
    window.removeEventListener('pointerup', up, true);
    window.removeEventListener('pointercancel', cancelPointer, true);
    window.removeEventListener('keydown', key, true);
    if (cancel || !event || Math.hypot(event.clientX - current.x, event.clientY - current.y) < 4) {
      callbacks.cancel(); return;
    }
    const rect = container.getBoundingClientRect();
    if (event.clientX < rect.left || event.clientX > rect.right || event.clientY < rect.top || event.clientY > rect.bottom) {
      callbacks.cancel(); return;
    }
    const ports = Array.from(container.querySelectorAll('.x6-node .x6-port circle[port]')).flatMap(circle => {
      const node = circle.closest('.x6-node');
      const id = node?.getAttribute('data-cell-id');
      if (!id?.startsWith('unit:') || !circle.getClientRects().length) return [];
      const box = circle.getBoundingClientRect();
      return [{ unit: id.slice(5), port: circle.getAttribute('port'), x: box.left + box.width / 2, y: box.top + box.height / 2 }];
    });
    const target = nearestPort(ports, event.clientX, event.clientY);
    if (target) callbacks.drop(target.unit, target.port); else callbacks.cancel();
  }
  function move(event) { if (dragging && event.pointerId === dragging.pointerId) preview(event.clientX, event.clientY); }
  function up(event) { if (dragging && event.pointerId === dragging.pointerId) finish(false, event); }
  function cancelPointer(event) { if (dragging && event.pointerId === dragging.pointerId) finish(true); }
  function key(event) { if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); finish(true); } }
  function start(event, side) {
    if (!enabled || dragging || event.button !== 0) return;
    event.preventDefault(); event.stopPropagation();
    dragging = { side, pointerId: event.pointerId, x: event.clientX, y: event.clientY };
    callbacks.start(side);
    window.addEventListener('pointermove', move, true);
    window.addEventListener('pointerup', up, true);
    window.addEventListener('pointercancel', cancelPointer, true);
    window.addEventListener('keydown', key, true);
  }
  const events = ['scale', 'translate', 'node:change:position', 'edge:change:vertices', 'render:done'];
  events.forEach(name => graph.on(name, schedule));
  const observer = new ResizeObserver(schedule);
  observer.observe(container);
  window.addEventListener('scroll', schedule, true);
  return {
    update(id, isEnabled) {
      if (dragging && (selected !== id || !isEnabled)) finish(true);
      selected = id; enabled = !!isEnabled; schedule();
    },
    dispose() {
      if (dragging) finish(true);
      events.forEach(name => graph.off(name, schedule));
      observer.disconnect(); window.removeEventListener('scroll', schedule, true);
      if (frame !== null) cancelAnimationFrame(frame);
      overlay.remove();
    }
  };
}
module.exports = { install, nearestPort };
