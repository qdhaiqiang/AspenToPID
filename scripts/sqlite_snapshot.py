#!/usr/bin/env python3
"""Create a verified, non-overwriting snapshot of the current local SQLite store."""
import argparse
from contextlib import closing
import hashlib
import os
from pathlib import Path
import sqlite3
import sys
import tempfile
import time

# This tool deliberately supports the current local schema only. Add a reviewed
# compatibility rule when migrations change; an unknown schema must not look safe.
MIGRATIONS = (202611180001, 202611180002, 202611190001, 202611200001,
              202611200002, 202611230001, 202611230002, 202611230003,
              202611230004, 202611240001, 202612010001, 202612080001, 202612170001, 202612170002)
SESSION_TABLES = {'work_sessions', 'session_messages', 'session_files', 'session_version_basis'}
TABLES = ('assets', 'asset_versions', 'drawing_evidence', 'dxf_reviews',
          'model_migration_plans', 'shared_model_revisions', 'reimport_evidence',
          'input_source_evidence', 'branch_preview_records', 't101_overlay_evidence', 'cad_export_baselines')


def open_readonly(path):
    path = Path(path).resolve(strict=True)
    if not path.is_file():
        raise ValueError('源数据库不是普通文件')
    return sqlite3.connect(path.as_uri() + '?mode=ro', uri=True, timeout=5)


def verify(connection):
    if connection.execute('PRAGMA integrity_check').fetchall() != [('ok',)]:
        raise ValueError('SQLite 完整性检查失败')
    if connection.execute('PRAGMA foreign_key_check').fetchone() is not None:
        raise ValueError('数据库外键检查失败')
    migrations = tuple(row[0] for row in connection.execute('SELECT id FROM schema_migrations ORDER BY id'))
    if migrations not in (MIGRATIONS, MIGRATIONS[:-1], MIGRATIONS[:-2], MIGRATIONS[:-3]):
        raise ValueError('数据库迁移版本不受此工具支持')
    existing = {row[0] for row in connection.execute("SELECT name FROM sqlite_master WHERE type='table'")}
    has_sessions = 202612080001 in migrations
    if existing.intersection(SESSION_TABLES) != (SESSION_TABLES if has_sessions else set()):
        raise ValueError('会话表与迁移版本不一致')
    if not set(TABLES).issubset(existing):
        raise ValueError('数据库缺少必需表')
    # Both sources and draft events carry independent checksums in this schema.
    counts = {}
    if ('engineering_knowledge' in existing) != (202612170001 in migrations):
        raise ValueError('知识库表与迁移版本不一致')
    if 'engineering_knowledge' in existing:
        counts['engineering_knowledge'] = connection.execute('SELECT count(*) FROM engineering_knowledge').fetchone()[0]
        if connection.execute("SELECT 1 FROM engineering_knowledge WHERE NOT json_valid(record_json) OR json_extract(record_json, '$.revision') IS NOT revision LIMIT 1").fetchone():
            raise ValueError('知识库版本记录无效')
    if ('design_review_events' in existing) != (202612170002 in migrations):
        raise ValueError('校审记录表与迁移版本不一致')
    if 'design_review_events' in existing:
        counts['design_review_events'] = connection.execute('SELECT count(*) FROM design_review_events').fetchone()[0]
        if connection.execute("SELECT 1 FROM design_review_events WHERE json_extract(record_json, '$.seq') IS NOT seq LIMIT 1").fetchone():
            raise ValueError('校审记录序号无效')
    if has_sessions:
        for table in SESSION_TABLES:
            counts[table] = connection.execute(f'SELECT count(*) FROM {table}').fetchone()[0]
        for digest, content in connection.execute('SELECT sha256,content FROM session_files'):
            if hashlib.sha256(content).hexdigest() != digest:
                raise ValueError('会话附件摘要不匹配')
    for table in ('input_source_evidence', 'reimport_evidence', 't101_overlay_evidence'):
        count = 0
        for sha, blob in connection.execute(f'SELECT source_sha256, source_bytes FROM {table}'):
            if not isinstance(blob, bytes) or hashlib.sha256(blob).hexdigest() != sha:
                raise ValueError(f'{table} 源文件摘要不匹配')
            count += 1
        counts[table] = count
    count = 0
    for events, events_hash, candidate, candidate_hash in connection.execute(
            'SELECT events_json, events_sha256, candidate_json, candidate_sha256 FROM branch_preview_records'):
        if any(hashlib.sha256(text.encode('utf-8')).hexdigest() != digest
               for text, digest in ((events, events_hash), (candidate, candidate_hash))):
            raise ValueError('支路草稿摘要不匹配')
        count += 1
    counts['branch_preview_records'] = count
    count = 0
    for rendered, digest in connection.execute('SELECT rendered_json, rendered_sha256 FROM cad_export_baselines'):
        if hashlib.sha256(rendered.encode('utf-8')).hexdigest() != digest:
            raise ValueError('CAD 导出基线摘要不匹配')
        count += 1
    counts['cad_export_baselines'] = count
    for table in ('assets', 'asset_versions'):
        counts[table] = connection.execute(f'SELECT count(*) FROM {table}').fetchone()[0]
    if connection.execute('SELECT 1 FROM assets a LEFT JOIN asset_versions v ON v.kind=a.kind AND v.asset_id=a.id AND v.version=a.head_version WHERE v.version IS NULL LIMIT 1').fetchone():
        raise ValueError('图纸或图例的当前版本不存在')
    return counts


def snapshot(source, destination, timeout=30):
    destination = Path(destination).expanduser().absolute()
    if any(Path(str(destination) + suffix).exists() for suffix in ('', '-wal', '-shm', '-journal')):
        raise FileExistsError('目标数据库或其 SQLite 附属文件已存在')
    if not destination.parent.is_dir():
        raise ValueError('目标目录不存在')
    fd, temporary = tempfile.mkstemp(prefix='.aspen-snapshot-', dir=destination.parent)
    os.close(fd)
    try:
        started = time.monotonic()
        def progress(_status, _remaining, _total):
            if time.monotonic() - started > timeout:
                raise TimeoutError('数据库快照超时')
        with closing(open_readonly(source)) as src, closing(sqlite3.connect(temporary)) as out:
            src.backup(out, pages=256, progress=progress, sleep=0.05)
            out.execute('PRAGMA journal_mode=DELETE')
            counts = verify(out)
        with open(temporary, 'rb') as file:
            os.fsync(file.fileno())
        # link() is atomic and fails if the requested target already exists.
        if any(Path(str(destination) + suffix).exists() for suffix in ('-wal', '-shm', '-journal')):
            raise FileExistsError('目标 SQLite 附属文件已存在')
        os.link(temporary, destination)
        return counts
    finally:
        os.unlink(temporary)


def main():
    parser = argparse.ArgumentParser(description='对当前版本的本地 SQLite 数据库创建或恢复到新文件；不会覆盖已有文件。')
    parser.add_argument('source', help='正在使用的数据库或已备份的 SQLite 文件')
    parser.add_argument('destination', help='不存在的新文件，恢复时也必须使用新文件')
    args = parser.parse_args()
    try:
        counts = snapshot(args.source, args.destination)
        print('已生成并检查新文件：' + str(Path(args.destination).absolute()))
        print('图纸/图例：{assets}；历史版本：{asset_versions}；源文件：{input_source_evidence}；重导入证据：{reimport_evidence}；T101 映射证据：{t101_overlay_evidence}；支路草稿：{branch_preview_records}'.format(**counts))
        print('该文件包含项目原文，请按项目权限保护；它不包含配置、密钥或其他外部文件。')
    except (OSError, sqlite3.Error, ValueError, TimeoutError) as error:
        print('快照未完成：' + str(error), file=sys.stderr)
        sys.exit(1)


if __name__ == '__main__':
    main()
