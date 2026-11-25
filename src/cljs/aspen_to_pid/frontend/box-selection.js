// A left-to-right window requires containment; right-to-left accepts intersection.
function matches(box, node, crossing) {
  if (crossing) return node.right >= box.left && node.left <= box.right && node.bottom >= box.top && node.top <= box.bottom;
  return node.left >= box.left && node.right <= box.right && node.top >= box.top && node.bottom <= box.bottom;
}

function install(graph, container, callbacks) {
  let drag = null;
  const box = document.createElement('div');
  box.className = 'selection-window';
  box.hidden = true;
  container.appendChild(box);
  function cleanup() {
    drag = null; box.hidden = true;
    window.removeEventListener('pointermove', move, true);
    window.removeEventListener('pointerup', up, true);
    window.removeEventListener('pointercancel', cancel, true);
    window.removeEventListener('keydown', key, true);
  }
  function update(event) {
    const containerRect = container.getBoundingClientRect();
    const x = Math.max(containerRect.left, Math.min(containerRect.right, event.clientX));
    const y = Math.max(containerRect.top, Math.min(containerRect.bottom, event.clientY));
    const left = Math.min(drag.x, x), top = Math.min(drag.y, y);
    const rect = {left, top, right: Math.max(drag.x, x), bottom: Math.max(drag.y, y)};
    Object.assign(box.style, {left: `${left-containerRect.left}px`, top: `${top-containerRect.top}px`,
      width: `${rect.right-left}px`, height: `${rect.bottom-top}px`});
    box.classList.toggle('crossing', x < drag.x);
    box.hidden = false;
    return {rect, crossing: x < drag.x};
  }
  function move(event) { if (drag && event.pointerId === drag.pointerId) update(event); }
  function up(event) {
    if (!drag || event.pointerId !== drag.pointerId) return;
    const moved = Math.hypot(event.clientX-drag.x,event.clientY-drag.y) >= 4;
    const selection = update(event);
    const ids = moved ? graph.getNodes().flatMap(node => {
      const data = node.getData();
      if (data?.entityKind !== 'unit' || !callbacks.selectable(node) || !node.isVisible()) return [];
      const view = graph.findViewByCell(node);
      const element = view?.container;
      if (!element?.getClientRects().length) return [];
      return matches(selection.rect, element.getBoundingClientRect(), selection.crossing) ? [data.entityId] : [];
    }) : null;
    cleanup();
    if (ids) callbacks.complete(ids); else callbacks.cancel();
  }
  function cancel(event) { if (drag && (!event || event.pointerId === drag.pointerId)) { cleanup(); callbacks.cancel(); } }
  function key(event) { if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); cancel(); } }
  function down(event) {
    if (!callbacks.enabled() || drag || event.button !== 0 || event.target.closest('.x6-cell, .reconnect-handle')) return;
    event.preventDefault(); event.stopPropagation();
    drag = {pointerId:event.pointerId,x:event.clientX,y:event.clientY};
    window.addEventListener('pointermove', move, true);
    window.addEventListener('pointerup', up, true);
    window.addEventListener('pointercancel', cancel, true);
    window.addEventListener('keydown', key, true);
  }
  container.addEventListener('pointerdown', down, true);
  return () => { if (drag) cancel(); container.removeEventListener('pointerdown', down, true); box.remove(); };
}
module.exports = { install, matches };
