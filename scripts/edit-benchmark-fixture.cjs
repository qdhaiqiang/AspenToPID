const base='../src/cljs/aspen_to_pid/frontend/', engine=require(base+'edit-actions.js');
const model=require('../fixtures/synthetic/methanol-water-30-99-simulation.json');
const pid=require(base+'continuous-candidate.js').candidateDefaults(model).pid;
const edges=model.streams.map((s,i)=>({id:'stream:'+s.id,points:[[100,500*i],[880,500*i]]}));
const cases=(process.argv[2]==='acceptance'?require('../fixtures/ai-edit/acceptance.json'):require('../fixtures/ai-edit/methanol.json')).map(([s,...expected])=>[engine.splitInstructions(s).clauses,...expected]);
console.log(JSON.stringify([{case:model,pid,mapping:{}},{nodes:[],labels:[],edges},cases]));
