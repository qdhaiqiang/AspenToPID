import { Type } from 'typebox';
import { createRequire } from 'node:module';
import { readFileSync } from 'node:fs';
const require = createRequire(import.meta.url);
const check = require(process.env.ASPEN_BENCH_CHECKER).check;
const cases = JSON.parse(readFileSync(process.env.ASPEN_BENCH_CASES, 'utf8'));
export default function(pi) {
  let toolCount = 0;
  pi.on('turn_start', (event, ctx) => {
    if (event.turnIndex >= 3) ctx.abort();
  });
  pi.on('tool_call', (_event, ctx) => {
    if (++toolCount > 2) {
      ctx.abort();
      return {block:true, reason:'Synthetic benchmark tool-call limit'};
    }
  });
  pi.registerTool({
    name: 'check_process_semantics', label: 'Check synthetic process semantics',
    description: 'Run the same limited deterministic semantic check on a named synthetic benchmark case.',
    parameters: Type.Object({ case_id: Type.String() }),
    async execute(_id, params) {
      const item = cases.find(item => item.id === params.case_id);
      if (!item) return {content:[{type:'text',text:'Unknown synthetic case'}], details:{}};
      const codes = check({units:item.units}).map(x=>x.code);
      return {content:[{type:'text',text:JSON.stringify({codes})}], details:{}};
    }
  });
}
