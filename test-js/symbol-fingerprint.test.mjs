import test from 'node:test';
import assert from 'node:assert/strict';
import { createRequire } from 'node:module';
import { createHash } from 'node:crypto';
import { mkdtemp, mkdir, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { rendererFiles, rendererFingerprint } from '../scripts/generate-symbol-fingerprint.mjs';

test('图例声明绑定的构建指纹与当前绘图及 CAD 输入一致', async () => {
  const generated = createRequire(import.meta.url)('../src/cljs/aspen_to_pid/frontend/symbol-fingerprint.js');
  assert.match(generated.rendererFingerprint, /^[a-f0-9]{64}$/);
  assert.equal(generated.rendererFingerprint, await rendererFingerprint());
});

test('构建准备在独立目录同步资源并重新生成图例指纹', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'aspen-build-prep-'));
  try {
    for (const path of [...rendererFiles, 'schema/aspen-result.schema.json', 'node_modules/antd/dist/reset.css', 'fixtures/synthetic/demo.json',
      'fixtures/project/t101-continuous.json', 'fixtures/project/t101-single-module.json',
      'fixtures/project/t101-reference-preview.png', 'fixtures/project/t101-reference-book.json']) {
      await mkdir(dirname(join(dir, path)), { recursive: true });
      await writeFile(join(dir, path), path.endsWith('t101-reference-book.json') ? '{}' : `fixture: ${path}\n`);
    }
    const script = fileURLToPath(new URL('../scripts/prepare-build.mjs', import.meta.url));
    const result = spawnSync(process.execPath, [script], { cwd: dir, encoding: 'utf8' });
    assert.equal(result.status, 0, result.stderr);
    const digest = createHash('sha256');
    for (const path of rendererFiles) {
      digest.update(path).update('\0').update(await readFile(join(dir, path))).update('\0');
    }
    const generated = await readFile(join(dir, 'src/cljs/aspen_to_pid/frontend/symbol-fingerprint.js'), 'utf8');
    assert.ok(generated.includes(digest.digest('hex')));
    assert.equal(await readFile(join(dir, 'resources/public/schema/aspen-result.schema.json'), 'utf8'),
      await readFile(join(dir, 'schema/aspen-result.schema.json'), 'utf8'));
    for (const file of ['t101-continuous.json', 't101-single-module.json'])
      assert.equal(await readFile(join(dir, 'resources/public/fixtures', file), 'utf8'), await readFile(join(dir, 'fixtures/project', file), 'utf8'));
    let previous = generated;
    for (const input of ['src/cljs/aspen_to_pid/frontend/vertex-tools.js',
                         'src/cljs/aspen_to_pid/frontend/branch-pid-labels.js',
                         'src/cljs/aspen_to_pid/frontend/pid_drag.cljs',
                         'src/cljs/aspen_to_pid/frontend/sheet_frame.cljs',
                         'src/cljs/aspen_to_pid/frontend/print-preflight.js', 'resources/public/style.css']) {
      assert.ok(rendererFiles.includes(input));
      await writeFile(join(dir, input), `changed renderer input ${input}`);
      const updated = spawnSync(process.execPath, [script], { cwd: dir, encoding: 'utf8' });
      assert.equal(updated.status, 0, updated.stderr);
      const next = await readFile(join(dir, 'src/cljs/aspen_to_pid/frontend/symbol-fingerprint.js'), 'utf8');
      assert.notEqual(next, previous);previous = next;
    }
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
});
