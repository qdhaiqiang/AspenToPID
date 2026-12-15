"""Linux production planner. No user input is interpreted as flags or paths."""
import ctypes
import os
from pathlib import Path
import pwd
import resource
import shutil
import sys

FRONTEND = 'src/cljs/aspen_to_pid/frontend/'
MODULES = ('edit-actions', 'instrument-edit', 'auto-labels', 'engineering-edits',
           'change-proposal', 'route-edit', 'model-editor', 'legacy-model-guard',
           'validation', 'bulk-proposal', 'bulk-layout')
PACKAGES = ('ajv', 'fast-deep-equal', 'fast-uri', 'require-from-string', 'json-schema-traverse')
ENTRY = 'scripts/ai-edit-worker/planner.cjs'


def main():
    if sys.argv[1:] not in ([], ['--self-test'], ['--pi']):
        raise SystemExit('unsupported worker')
    account = pwd.getpwnam('aspen-edit')
    if account.pw_uid == 0 or account.pw_gid == 0:
        raise SystemExit('privileged worker')
    root = Path(__file__).resolve().parents[2]
    online = sys.argv[1:] == ['--pi']
    runtime = root / '.edit-runtime'
    node = (runtime / 'node' if online else Path(shutil.which('node'))).resolve(strict=True)
    if os.getuid() == 0:
        os.setgroups([])
        os.setgid(account.pw_gid)
        os.setuid(account.pw_uid)
    if os.getuid() != account.pw_uid or os.getgid() != account.pw_gid:
        raise SystemExit('wrong worker identity')
    if ctypes.CDLL(None).prctl(38, 1, 0, 0, 0) != 0:  # PR_SET_NO_NEW_PRIVS
        raise SystemExit('cannot lock privileges')
    args = ['/usr/bin/bwrap', '--unshare-all', '--unshare-user', '--die-with-parent',
            '--new-session', '--cap-drop', 'ALL', '--proc', '/proc', '--dev', '/dev',
            '--ro-bind', str(node), '/node']
    for lib in ['/lib', '/lib64', '/usr/lib/x86_64-linux-gnu']:
        args += ['--ro-bind', lib, lib]
    allow = [ENTRY] + [FRONTEND + m + '.js' for m in MODULES] + ['node_modules/' + p for p in PACKAGES]
    if online:
        allow = ['scripts/ai-edit-worker/worker.mjs']
        args += ['--ro-bind', str(runtime / 'node_modules'), '/app/node_modules',
                 '--tmpfs', '/tmp', '--dir', '/tmp/home']
    for item in allow:
        src = root / item
        if src.resolve(strict=True) != src:
            raise SystemExit('unsupported dependency path')
        args += ['--ro-bind', str(src), '/app/' + item]
    args += ['--remount-ro', '/', '--chdir', '/app', '--', '/node', '--max-old-space-size=160']
    if online:
        args += ['/app/scripts/ai-edit-worker/worker.mjs', 'pi']
    elif sys.argv[1:]:
        args += ['-e', """
const fs=require('node:fs'), os=require('node:os'), assert=require('node:assert/strict');
assert(process.getuid()>0);
assert.deepEqual(Object.keys(os.networkInterfaces()).filter(x=>x!=='lo'),[]);
for(const p of ['/home','/root','/mnt','/app/.env','/app/data','/bin/sh','/app/scripts/ai-edit-worker/worker.mjs'])
  assert(!fs.existsSync(p));
assert.throws(()=>fs.writeFileSync('/app/test','x'));
assert.equal(fs.readFileSync('/proc/self/status','utf8').match(/CapEff:\\s*(\\w+)/)[1], '0000000000000000');
require('./src/cljs/aspen_to_pid/frontend/engineering-edits.js');
console.log('isolated planner ok uid='+process.getuid());
"""]
    else:
        args += ['/app/' + ENTRY, 'local']
    for limit, value in [(resource.RLIMIT_CPU, 8), (resource.RLIMIT_NOFILE, 96),
                         (resource.RLIMIT_NPROC, 96), (resource.RLIMIT_CORE, 0),
                         (resource.RLIMIT_FSIZE, 1048576 if online else 0)]:
        resource.setrlimit(limit, (value, value))
    os.chdir('/')
    os.execve(args[0], args, {'HOME': '/tmp/home' if online else '/nonexistent', 'LANG': 'C.UTF-8', 'PATH': '/nonexistent'})


if __name__ == '__main__':
    main()
