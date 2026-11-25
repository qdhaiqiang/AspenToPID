/* CAD-style navigation: zoom is provided by X6; middle drag changes only the view. */
function clampTranslation(value, start, size, scale, viewport) {
  if (![value, start, size, scale, viewport].every(Number.isFinite) || size <= 0 || scale <= 0 || viewport <= 0) return value;
  const visible = Math.min(80, size * scale / 2, viewport / 3);
  const min = visible - (start + size) * scale;
  const max = viewport - visible - start * scale;
  return Math.max(min, Math.min(max, value));
}

function install(graph, container, fitOptions) {
  let drag = null, lastClick = null;
  function finish(event) {
    if (!drag || (event && event.pointerId !== drag.id)) return;
    if (event) event.preventDefault();
    if (!drag.moved && event && event.type === 'pointerup') lastClick = {time: Date.now(), x: event.clientX, y: event.clientY};
    else lastClick = null;
    drag = null;
    container.classList.remove('is-middle-panning');
    window.removeEventListener('pointermove', move, true);
    window.removeEventListener('pointerup', finish, true);
    window.removeEventListener('pointercancel', finish, true);
    window.removeEventListener('blur', cancel, true);
  }
  function cancel() { finish(); }
  function move(event) {
    if (!drag || event.pointerId !== drag.id) return;
    // A release outside the window may not produce pointerup here.
    if ((event.buttons & 4) === 0) { finish(); return; }
    event.preventDefault();
    const dx = event.clientX - drag.x, dy = event.clientY - drag.y;
    if (Math.hypot(event.clientX - drag.startX, event.clientY - drag.startY) > 3) drag.moved = true;
    drag.x = event.clientX; drag.y = event.clientY;
    const area = graph.getContentArea(), scale = graph.scale(), translation = graph.translate();
    graph.translate(clampTranslation(translation.tx + dx, area.x, area.width, scale.sx, container.clientWidth),
                    clampTranslation(translation.ty + dy, area.y, area.height, scale.sy, container.clientHeight));
  }
  function down(event) {
    if (event.button !== 1 || drag) return;
    event.preventDefault(); event.stopPropagation();
    if (lastClick && Date.now() - lastClick.time < 400 && Math.hypot(event.clientX-lastClick.x,event.clientY-lastClick.y)<8) {
      lastClick = null;
      graph.zoomToFit(fitOptions);
      return;
    }
    drag = {id: event.pointerId, x: event.clientX, y: event.clientY, startX: event.clientX, startY: event.clientY, moved: false};
    container.classList.add('is-middle-panning');
    window.addEventListener('pointermove', move, true);
    window.addEventListener('pointerup', finish, true);
    window.addEventListener('pointercancel', finish, true);
    window.addEventListener('blur', cancel, true);
  }
  function aux(event) { if (event.button === 1) event.preventDefault(); }
  container.addEventListener('pointerdown', down, true);
  container.addEventListener('auxclick', aux);
  return () => { finish(); container.removeEventListener('pointerdown', down, true); container.removeEventListener('auxclick', aux); };
}

module.exports = { install, clampTranslation };
