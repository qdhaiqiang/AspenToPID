import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtempSync, writeFileSync, readFileSync, existsSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { spawnSync } from 'node:child_process';

const entry = (flow, temperature) => ({ mass_flow_kg_h: flow, temperature_c: temperature, pressure_pa: 100,
  components: { A: { mass_fraction: 1 } } });
const run = { case_id: 'TEST-CONT', model: 'RADFRAC / continuous steady-state', status: 'ASPEN_RUN_COMPLETED',
  validation: { passed: true, apw_reopen_passed: true, purity_target_met: false }, apw_reopen_validation: { passed: true },
  streams: { FEED: entry(100, 25), DIST: entry(60, 50), BOTTOM: entry(40, 80) } };

test('限定映射保留运行来源、单位与未达标状态，拒绝失败运行', () => {
  const dir = mkdtempSync(join(tmpdir(), 'aspen-import-'));
  try {
    const input = join(dir, 'run.json'), output = join(dir, 'case.json');
    writeFileSync(input, JSON.stringify(run));
    let result = spawnSync(process.execPath, ['scripts/import-t101-run.mjs', input, output, '--confirm-t101cont-mapping']);
    assert.equal(result.status, 0, result.stderr.toString());
    const model = JSON.parse(readFileSync(output, 'utf8'));
    assert.equal(model.units.length, 1);
    assert.equal(model.streams[0].temperature_k, 298.15);
    assert.equal(model.streams[0].field_provenance.temperature_k.origin, 'calculation');
    assert.match(model.provenance.notes, /未达标/);
    assert.match(model.provenance.source_reference, /^sha256:/);
    assert.equal(spawnSync(process.execPath, ['scripts/import-t101-run.mjs', input, output, '--confirm-t101cont-mapping']).status, 1);
    writeFileSync(input, JSON.stringify({ ...run, validation: { passed: false } }));
    const rejected = join(dir, 'rejected.json');
    result = spawnSync(process.execPath, ['scripts/import-t101-run.mjs', input, rejected, '--confirm-t101cont-mapping']);
    assert.equal(result.status, 1);
    assert.equal(existsSync(rejected), false);
  } finally { rmSync(dir, { recursive: true, force: true }); }
});

test('浏览器与命令行共用单块映射，保留源文件摘要', async () => {
  const { default: importer } = await import('../src/cljs/aspen_to_pid/frontend/aspen-t101-import.js');
  const bytes = new TextEncoder().encode(JSON.stringify(run));
  const file = { size: bytes.length, arrayBuffer: async () => bytes.buffer };
  const model = await importer.readT101File(file);
  assert.equal(model.schema_version, '0.2.0');
  assert.match(model.provenance.source_reference, /^sha256:[a-f0-9]{64}$/);
  assert.equal(model.streams[0].temperature_k, 298.15);
  await assert.rejects(() => importer.readT101File({ size: 3 * 1024 * 1024 }));
});
