// Deterministic rules run separately from the model. Never execute model output.
const engine = require('../../src/cljs/aspen_to_pid/frontend/edit-actions.js');
require('node:readline').createInterface({input:process.stdin}).once('line',line=>{
  const {clauses,answers,hints,context,excluded}=JSON.parse(line);
  context.extra=require('../../src/cljs/aspen_to_pid/frontend/engineering-edits.js').extra;
  const result=engine.makePlan(clauses,hints?.map(x=>x.kind)||[],answers||{},{...context,excluded:excluded||[],hints});
  process.stdout.write(JSON.stringify(result)+'\n',()=>process.exit(0));
});
