import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtempSync, writeFileSync, readFileSync, existsSync, rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {spawnSync} from 'node:child_process';
import importer from '../src/cljs/aspen_to_pid/frontend/aspen-t101-import.js';
const record = (flow, temp) => ({mass_flow_kg_h:flow, temperature_c:temp, pressure_pa:100, components:{A:{mass_fraction:1}}});
const run = {case_id:'TEST-CONT', model:'RADFRAC / continuous steady-state', status:'ASPEN_RUN_COMPLETED',
  validation:{passed:true,apw_reopen_passed:true},apw_reopen_validation:{passed:true},
  streams:{FEED:record(100,25),DIST:record(60,50),BOTTOM:record(40,80)}};
const overlay = {schema:'T101-PFD-RUN-OVERLAY-1.0',stream_mapping:{
  103:{aspen_stream:'FEED',values:run.streams.FEED},109:{aspen_stream:'DIST',values:run.streams.DIST},111:{aspen_stream:'BOTTOM',values:run.streams.BOTTOM}}};
test('显式运行映射保留数据和来源，拒绝不一致映射及覆盖已有文件', () => {
  const dir=mkdtempSync(join(tmpdir(),'pfd-overlay-'));
  try {
    const input=join(dir,'case.json'), mapping=join(dir,'mapping.json'), output=join(dir,'out.json'), rejected=join(dir,'rejected.json');
    const model=importer.mapT101(run,'a'.repeat(64));writeFileSync(input,JSON.stringify(model));writeFileSync(mapping,JSON.stringify(overlay));
    const execute=(target)=>spawnSync(process.execPath,['scripts/apply-t101-pfd-overlay.mjs',input,mapping,target]);
    let result=execute(output);assert.equal(result.status,0,result.stderr.toString());
    const converted=JSON.parse(readFileSync(output,'utf8'));
    assert.deepEqual(converted.streams.map(s=>[s.id,s.tag,s.name]),[['FEED','103','塔进料'],['DIST','109','馏出产品'],['BOTTOM','111','塔底物流']]);
    assert.match(converted.streams[0].field_provenance.tag.source_reference,/^sha256:[a-f0-9]{64}/);
    assert.equal(converted.streams[0].mass_flow_kg_h,model.streams[0].mass_flow_kg_h);
    assert.equal(execute(output).status,1);
    const named=join(dir,'named.json');
    result=spawnSync(process.execPath,['scripts/apply-t101-pfd-overlay.mjs',input,mapping,named,'己二醇']);
    assert.equal(result.status,0,result.stderr.toString());
    assert.deepEqual(JSON.parse(readFileSync(named,'utf8')).streams.map(s=>s.name),['含己二醇进料','含己二醇馏出液','含己二醇塔底液']);
    const bad=structuredClone(overlay);bad.stream_mapping['109'].values.pressure_pa=999;writeFileSync(mapping,JSON.stringify(bad));
    result=execute(rejected);assert.equal(result.status,1);assert.equal(existsSync(rejected),false);
    bad.stream_mapping['109'].aspen_stream='FEED';writeFileSync(mapping,JSON.stringify(bad));
    assert.equal(execute(rejected).status,1);assert.equal(existsSync(rejected),false);
  } finally {rmSync(dir,{recursive:true,force:true});}
});
