/* P&ID candidate illustration on explicit branch topology; no new process or control relationship is inferred. */
const {layoutBranchPreview} = require('./branch-diagram.js');
const {layoutPid} = require('./pid_diagram.js');

async function layoutBranchPid(model, symbols, mapping, positions = {}, routes = {}, offsets = {}, pid = null, annotations = []) {
  const junctionPositions = Object.fromEntries(Object.entries(positions)
    .filter(([id]) => id.startsWith('junction:')).map(([id, point]) => [id.slice('junction:'.length), point]));
  const base = await layoutBranchPreview(model, symbols, mapping, positions, routes, offsets, junctionPositions);
  return layoutPid(model, symbols, mapping, positions, routes, pid, base, {avoidCandidateBoxes:true,usePortMidpoint:true,annotations});
}
module.exports = {layoutBranchPid};
