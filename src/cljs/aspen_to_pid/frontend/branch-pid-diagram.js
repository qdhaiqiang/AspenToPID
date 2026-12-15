/* P&ID candidate illustration on explicit branch topology; no new process or control relationship is inferred. */
const {layoutBranchPreview} = require('./branch-diagram.js');
const {layoutPid,pfdToPidScale} = require('./pid_diagram.js');

async function layoutBranchPid(model, symbols, mapping, positions = {}, routes = {}, offsets = {}, pid = null, annotations = [], inlineAnchors = false) {
  const junctionPositions = Object.fromEntries(Object.entries(positions)
    .filter(([id]) => id.startsWith('junction:')).map(([id, point]) => [id.slice('junction:'.length), point]));
  const base = await layoutBranchPreview(model, symbols, mapping, positions, routes, offsets, junctionPositions);
  // P&ID scales the spacing between nodes but keeps symbol widths fixed.
  // Center the automatic outlet under the junction in the final coordinates,
  // so its first segment cannot overlap the horizontal through-flow.
  const byId=new Map(base.nodes.map(node=>[node.id,node]));
  for(const edge of base.edges) {
    const outlet=byId.get(edge.target.cell), junction=byId.get(edge.source.cell);
    if(junction?.data?.entityKind!=='junction' || !outlet?.id.startsWith('boundary:out:') ||
       positions[outlet.id] || edge.vertices?.length || outlet.y<=junction.y) continue;
    const x=junction.x*pfdToPidScale+junction.width/2-outlet.width/2;
    const clear=base.nodes.every(n=>n===outlet || n===junction ||
      n.x*pfdToPidScale+n.width+25<=x || n.x*pfdToPidScale>=x+outlet.width+25 ||
      n.y+n.height+25<=junction.y || n.y>=outlet.y+outlet.height+25);
    if(clear) outlet.x=x/pfdToPidScale;
  }
  return layoutPid(model, symbols, mapping, positions, routes, pid, base, {avoidCandidateBoxes:true,usePortMidpoint:true,annotations,inlineAnchors,labelOffsets:offsets});
}
module.exports = {layoutBranchPid};
