// Creates synthetic reimport evidence and a branch draft in a disposable local service.
import assert from 'node:assert/strict';
import {createHash,randomUUID} from 'node:crypto';
const [origin,id,flag]=process.argv.slice(2), url=new URL(origin || 'http://invalid');
if(flag!=='--synthetic-only'||!['127.0.0.1','localhost','::1'].includes(url.hostname)) throw Error('Usage: node scripts/prepare-backup-fixture.mjs LOCAL_URL SYNTHETIC_DRAWING_ID --synthetic-only');
async function call(path,options){const r=await fetch(origin+path,options),text=await r.text();if(!r.ok)throw Error(`HTTP ${r.status}: ${text}`);return JSON.parse(text)}
const post=body=>({method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify(body)});
const head=await call(`/api/assets/drawing/${id}`);assert.equal(head.version,3);assert.equal(head.snapshot.case.provenance.origin,'synthetic');
const page=head.snapshot.drawing_book.active_id, plan=await call(`/api/drawings/${id}/versions/3/model-migration-plans`,post({assignments:{[page]:'model-a'}}));
await call(`/api/drawings/${id}/versions/3/model-migration-commit`,post({plan_id:plan.id}));
const incoming=structuredClone(head.snapshot.case);incoming.title='合成快照重导入验证';const bytes=Buffer.from(JSON.stringify(incoming)),sha=createHash('sha256').update(bytes).digest('hex');
const headers={'content-type':'application/json','x-source-sha256':sha,'x-structural-selection':'case:field:title'};
await call(`/api/drawings/${id}/versions/4/shared-models/model-a/reimport-file-preview`,{method:'POST',headers,body:bytes});
await call(`/api/drawings/${id}/versions/4/shared-models/model-a/reimports`,{method:'POST',headers:{...headers,'x-reimport-confirm':'apply'},body:bytes});
const draft=await call(`/api/drawings/${id}/versions/5/branch-drafts`,post({page_id:page,client_draft_id:randomUUID(),name:'快照验证支路草稿',events:[{kind:'apply',operations:[{action:'add-junction',junction:{id:'backup-j',name:'合成连接点',ports:[{id:'in',direction:'in'},{id:'out',direction:'out'}],source:{origin:'manual',source_reference:'合成快照验证'}}}]}]}));
const saved=await call(`/api/assets/drawing/${id}`);assert.equal(saved.version,5);assert.equal(saved.snapshot.case.title,incoming.title);
console.log(JSON.stringify({drawing:id,versions:[1,2,3,4,5],page,draft:draft.id,sha,source:bytes.toString('base64')}));
