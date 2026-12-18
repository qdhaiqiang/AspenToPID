import hashlib
from contextlib import closing
import importlib.util
from pathlib import Path
import sqlite3
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('sqlite_snapshot', ROOT / 'scripts/sqlite_snapshot.py')
snapshot = importlib.util.module_from_spec(spec)
spec.loader.exec_module(snapshot)


class SnapshotTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.base = Path(self.temp.name)
        self.source = self.base / 'source.sqlite'
        self.out = self.base / 'out.sqlite'
        self.db = sqlite3.connect(self.source)
        self.addCleanup(self.db.close)
        for file in sorted((ROOT / 'resources/migrations').glob('*.up.sql')):
            self.db.executescript(file.read_text())
        self.db.execute('CREATE TABLE schema_migrations (id INTEGER PRIMARY KEY)')
        self.db.executemany('INSERT INTO schema_migrations VALUES (?)', [(x,) for x in snapshot.MIGRATIONS])
        self.db.execute("INSERT INTO work_sessions VALUES ('s','示例','t','t')")
        self.db.execute("INSERT INTO session_messages(id,session_id,role,kind,text,created_at) VALUES ('first','s','user','opening','原始要求','t')")
        self.db.execute("INSERT INTO assets VALUES ('a','drawing','示例',2,'t','t','s')")
        for version in (1, 2):
            self.db.execute("INSERT INTO asset_versions VALUES ('a','drawing',?,?,NULL,'',?, 't')", (version, version - 1 or None, '{}'))
        raw = b'synthetic source'
        self.db.execute("INSERT INTO input_source_evidence VALUES ('drawing','a',1,'page',?,'contract-json',?,'t')", (hashlib.sha256(raw).hexdigest(), raw))
        self.db.commit()

    def test_online_wal_snapshot_and_restore(self):
        self.db.execute('PRAGMA journal_mode=WAL')
        self.db.execute('PRAGMA wal_autocheckpoint=0')
        self.db.execute("UPDATE assets SET name='uncheckpointed' WHERE id='a'")
        self.db.commit()
        self.assertTrue(Path(str(self.source) + '-wal').exists())
        counts = snapshot.snapshot(self.source, self.out)
        self.assertEqual((counts['asset_versions'], counts['input_source_evidence']), (2, 1))
        restored = self.base / 'restored.sqlite'
        snapshot.snapshot(self.out, restored)
        with closing(snapshot.open_readonly(restored)) as conn:
            self.assertEqual(conn.execute('SELECT name FROM assets').fetchone()[0], 'uncheckpointed')
            self.assertEqual(conn.execute('SELECT source_bytes FROM input_source_evidence').fetchone()[0], b'synthetic source')
            self.assertEqual(conn.execute('SELECT count(*) FROM asset_versions').fetchone()[0], 2)
        self.assertFalse(Path(str(restored) + '-wal').exists())

    def test_session_attachments_and_original_message_survive_restore(self):
        content = b'synthetic attachment'
        self.db.execute("INSERT INTO session_files(message_seq,name,media_type,purpose,sha256,content) VALUES (1,'a.png','image/png','图例',?,?)",
                        (hashlib.sha256(content).hexdigest(), content))
        self.db.commit()
        self.assertEqual(snapshot.snapshot(self.source, self.out)['session_files'], 1)
        with closing(snapshot.open_readonly(self.out)) as restored:
            self.assertEqual(restored.execute('SELECT text,content FROM session_files JOIN session_messages ON message_seq=seq').fetchone(),
                             ('原始要求', content))
        self.out.unlink()
        self.db.execute("UPDATE session_files SET content=x'01'")
        self.db.commit()
        with self.assertRaisesRegex(ValueError, '会话附件摘要'):
            snapshot.snapshot(self.source, self.out)

    def test_knowledge_history_survives_backup_and_prevents_rollback(self):
        entry = ('DIST-PC-017', 2, '{"revision":2,"status":"pending"}')
        self.db.execute('INSERT INTO engineering_knowledge VALUES (?,?,?)', entry)
        self.db.commit()
        self.assertEqual(snapshot.snapshot(self.source, self.out)['engineering_knowledge'], 1)
        with closing(snapshot.open_readonly(self.out)) as restored:
            self.assertEqual(restored.execute('SELECT * FROM engineering_knowledge').fetchone(), entry)
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.execute("DELETE FROM engineering_knowledge")
        self.db.rollback()
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.executescript((ROOT / 'resources/migrations/202612170001-engineering-knowledge.down.sql').read_text())

    def test_reviewed_migration_list_matches_project(self):
        actual = tuple(sorted(int(path.name.split('-', 1)[0]) for path in
                              (ROOT / 'resources/migrations').glob('*.up.sql')))
        self.assertEqual(snapshot.MIGRATIONS, actual,
                         '新迁移须先审核其数据和完整性要求，再更新快照工具')

    def test_t101_overlay_evidence_survives_and_corruption_is_rejected(self):
        raw = b'synthetic overlay evidence'
        digest = hashlib.sha256(raw).hexdigest()
        self.db.execute("INSERT INTO t101_overlay_evidence (drawing_id, source_sha256, source_bytes, created_at) VALUES ('a', ?, ?, 't')", (digest, raw))
        self.db.commit()
        counts = snapshot.snapshot(self.source, self.out)
        self.assertEqual(counts['t101_overlay_evidence'], 1)
        with closing(snapshot.open_readonly(self.out)) as restored:
            self.assertEqual(restored.execute('SELECT source_sha256, source_bytes FROM t101_overlay_evidence').fetchone(), (digest, raw))
        self.out.unlink()
        self.db.execute('DROP TRIGGER t101_overlay_evidence_no_update')
        self.db.execute("UPDATE t101_overlay_evidence SET source_bytes=x'01'")
        self.db.commit()
        with self.assertRaisesRegex(ValueError, 't101_overlay_evidence.*摘要'): snapshot.snapshot(self.source, self.out)
        self.assertFalse(self.out.exists())

    def test_refuses_existing_target_or_orphan_sidecar(self):
        self.out.write_bytes(b'keep')
        with self.assertRaises(FileExistsError): snapshot.snapshot(self.source, self.out)
        self.assertEqual(self.out.read_bytes(), b'keep')
        self.out.unlink()
        Path(str(self.out) + '-wal').write_bytes(b'keep')
        with self.assertRaises(FileExistsError): snapshot.snapshot(self.source, self.out)
        self.assertFalse(self.out.exists())

    def test_cad_baseline_is_backed_up_and_corruption_is_detected(self):
        data = '{"version":2}'
        digest = hashlib.sha256(data.encode()).hexdigest()
        self.db.execute("INSERT INTO cad_export_baselines (id,drawing_id,version,rendered_json,rendered_sha256,created_at) VALUES ('b','a',2,?,?, 't')", (data, digest))
        self.db.commit()
        self.assertEqual(snapshot.snapshot(self.source, self.out)['cad_export_baselines'], 1)
        with self.assertRaises(sqlite3.IntegrityError):
            self.db.executescript((ROOT / 'resources/migrations/202612010001-create-cad-export-baselines.down.sql').read_text())
        self.out.unlink()
        self.db.execute('DROP TRIGGER cad_export_baselines_no_update')
        self.db.execute("UPDATE cad_export_baselines SET rendered_json='{}'")
        self.db.commit()
        with self.assertRaisesRegex(ValueError, 'CAD 导出基线摘要'): snapshot.snapshot(self.source, self.out)
        self.assertFalse(self.out.exists())

    def test_bad_source_hash_rejected_without_output(self):
        self.db.execute('DROP TRIGGER input_source_evidence_no_update')
        self.db.execute("UPDATE input_source_evidence SET source_bytes=x'01'")
        self.db.commit()
        with self.assertRaisesRegex(ValueError, '摘要'): snapshot.snapshot(self.source, self.out)
        self.assertFalse(self.out.exists())
        self.assertEqual(list(self.base.glob('.aspen-snapshot-*')), [])

    def test_unrecognized_schema_and_missing_head_rejected(self):
        self.db.execute('INSERT INTO schema_migrations VALUES (999999999999)')
        self.db.commit()
        with self.assertRaisesRegex(ValueError, '迁移版本'): snapshot.snapshot(self.source, self.out)
        self.db.execute('DELETE FROM schema_migrations WHERE id=999999999999')
        self.db.execute("UPDATE assets SET head_version=3 WHERE id='a'")
        self.db.commit()
        with self.assertRaisesRegex(ValueError, '当前版本'): snapshot.snapshot(self.source, self.out)
        self.assertFalse(self.out.exists())

    def test_reimport_and_draft_hashes_survive_or_reject_corruption(self):
        data = b'reimport source'
        self.db.execute("INSERT INTO reimport_evidence (drawing_id,version,base_version,model_id,source_sha256,source_bytes,selection_json,changes_json,created_at) VALUES ('a',2,1,'model',?,?, '[]','[]','t')", (hashlib.sha256(data).hexdigest(), data))
        events, candidate = '[]', '{}'
        self.db.execute("INSERT INTO branch_preview_records VALUES ('draft','a',1,'page','draft',?,?,?,?, '1.12.0','t')", (events, hashlib.sha256(events.encode()).hexdigest(), candidate, hashlib.sha256(candidate.encode()).hexdigest()))
        self.db.commit()
        counts = snapshot.snapshot(self.source, self.out)
        self.assertEqual((counts['reimport_evidence'], counts['branch_preview_records']), (1, 1))
        with closing(snapshot.open_readonly(self.out)) as restored:
            self.assertEqual(restored.execute('SELECT source_bytes FROM reimport_evidence').fetchone()[0], data)
            self.assertEqual(restored.execute('SELECT events_json, candidate_json FROM branch_preview_records').fetchone(), (events, candidate))
        self.out.unlink()
        self.db.execute("UPDATE branch_preview_records SET candidate_json='tampered'")
        self.db.commit()
        with self.assertRaisesRegex(ValueError, '支路草稿摘要'): snapshot.snapshot(self.source, self.out)
        self.assertFalse(self.out.exists())
        self.db.execute("UPDATE branch_preview_records SET candidate_json='{}'")
        self.db.execute("UPDATE reimport_evidence SET source_bytes=x'01'")
        self.db.commit()
        with self.assertRaisesRegex(ValueError, '摘要'): snapshot.snapshot(self.source, self.out)
        self.assertFalse(self.out.exists())

    def test_foreign_key_violation_rejected(self):
        self.db.execute("INSERT INTO asset_versions VALUES ('missing','drawing',1,NULL,NULL,'','{}','t')")
        self.db.commit()
        with self.assertRaisesRegex(ValueError, '外键'): snapshot.snapshot(self.source, self.out)
        self.assertFalse(self.out.exists())

if __name__ == '__main__':
    unittest.main()
