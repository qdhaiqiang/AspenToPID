// Report end-to-end plan checks, including failed turns, without logging prompts or keys.
import {readFileSync} from 'node:fs';
import {join} from 'node:path';
import assert from 'node:assert/strict';
const [folder,suite='methanol',rounds='3']=process.argv.slice(2);
assert(folder&&['methanol','acceptance'].includes(suite));
const load=path=>JSON.parse(readFileSync(new URL(path,import.meta.url)));
const tests=load('../fixtures/ai-edit/'+suite+'.json');
const rates=load('./ai-edit-worker/node_modules/@earendil-works/pi-ai/dist/providers/data/deepseek.json')['openai-completions']['chat:deepseek-flash'].cost;
const summary={suite,rounds:+rounds,estimated_usd_per_million:rates,results:{}};
for(const mode of ['local','direct','pi']){
  const rows=readFileSync(join(folder,mode+'.jsonl'),'utf8').trim().split('\n').map(s=>JSON.parse(s));
  const expected=new Set(tests.flatMap((t,i)=>Array.from({length:+rounds},(_,r)=>(i+1)+'/'+(r+1))));
  for(const r of rows){
    assert.equal(r.mode,mode);assert(expected.delete(r.case+'/'+r.round));assert.equal(tests[r.case-1][1],r.expected);
  }
  assert.equal(expected.size,0);
  const times=rows.map(x=>x.ms).sort((a,b)=>a-b);
  const pct=q=>times[Math.ceil(times.length*q)-1];
  const sum=f=>rows.reduce((s,r)=>s+f(r),0),ok=rows.filter(r=>r.ok).length;
  const queries=rows.filter(r=>r.expected.startsWith('?'));
  const price=sum(({tokens:t})=>t?((t.input-t.cached)*rates.input+t.cached*rates.cacheRead+t.output*rates.output)/1e6:0);
  summary.results[mode]={ok,total:rows.length,passed_cases:tests.filter((_,i)=>rows.filter(x=>x.case===i+1).every(r=>r.ok)).length,
    clarifications:queries.filter(r=>r.ok).length,expected_clarifications:queries.length,
    invalid_questions:rows.filter(x=>!x.ok&&x.result?.startsWith('?')).length,
    correct_actions:ok-queries.filter(r=>r.ok).length,expected_actions:rows.length-queries.length,
    failures:rows.filter(x=>x.error).length,median_ms:pct(.5),p95_ms:pct(.95),
    requests_reported:sum(r=>r.requests||0),tools:sum(r=>r.calls||0),
    missing_usage:sum(r=>Number(mode!=='local'&&!r.tokens?.reported)),
    estimated_usd_per_success:ok?Number((price/ok).toFixed(6)):null};
}
console.log(JSON.stringify(summary,null,2));
