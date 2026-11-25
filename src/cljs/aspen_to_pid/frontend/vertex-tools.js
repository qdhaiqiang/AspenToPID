/* Keep vertex handles reachable when a segment handle occupies the same place. */
function raiseVertexHandles(container) {
  for (const tools of container.querySelectorAll('.x6-edge-tools')) {
    for (const vertex of tools.querySelectorAll('.x6-edge-tool-vertices .x6-edge-tool-vertex')) {
      if (vertex.parentElement !== tools) tools.appendChild(vertex);
    }
  }
}
function installVertexPriority(container) {
  let frame = 0;
  const relevant = node => node?.nodeType === 1 &&
    (node.matches?.('.x6-edge-tools, .x6-edge-tool-vertices') || node.closest?.('.x6-edge-tools') || node.querySelector?.('.x6-edge-tools'));
  const observer = new MutationObserver(records => {
    if (!records.some(record => relevant(record.target) || Array.from(record.addedNodes).some(relevant))) return;
    if (!frame) frame = requestAnimationFrame(() => { frame = 0; raiseVertexHandles(container); });
  });
  observer.observe(container, {childList:true, subtree:true});
  return () => { observer.disconnect(); if (frame) cancelAnimationFrame(frame); };
}
module.exports = {raiseVertexHandles, installVertexPriority};
