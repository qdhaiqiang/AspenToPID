CREATE TABLE work_sessions (
  id TEXT PRIMARY KEY, title TEXT NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL
);
--;;
CREATE TABLE session_messages (
  seq INTEGER PRIMARY KEY AUTOINCREMENT, id TEXT NOT NULL, session_id TEXT NOT NULL REFERENCES work_sessions(id),
  role TEXT NOT NULL, kind TEXT NOT NULL, text TEXT NOT NULL, source TEXT, created_at TEXT NOT NULL,
  UNIQUE(session_id,id)
);
--;;
CREATE TABLE session_files (
  id INTEGER PRIMARY KEY, message_seq INTEGER NOT NULL REFERENCES session_messages(seq),
  name TEXT NOT NULL, media_type TEXT NOT NULL, purpose TEXT NOT NULL, sha256 TEXT NOT NULL, content BLOB NOT NULL
);
--;;
CREATE INDEX session_files_by_message ON session_files(message_seq);
--;;
CREATE INDEX session_messages_by_session ON session_messages(session_id,seq);
--;;
ALTER TABLE assets ADD COLUMN session_id TEXT REFERENCES work_sessions(id);
--;;
CREATE INDEX assets_by_session ON assets(session_id,kind,updated_at);
--;;
INSERT INTO work_sessions SELECT id,name,created_at,updated_at FROM assets WHERE kind='drawing';
--;;
UPDATE assets SET session_id=id WHERE kind='drawing';
--;;
INSERT INTO session_messages(id,session_id,role,kind,text,created_at)
SELECT 'legacy',id,'assistant','legacy','这份图纸创建于会话功能启用前。以下为第一版保存的工艺数据。',created_at
FROM assets WHERE kind='drawing';
--;;
CREATE TABLE session_version_basis (
  drawing_id TEXT NOT NULL, version INTEGER NOT NULL, session_id TEXT NOT NULL, through_seq INTEGER NOT NULL,
  PRIMARY KEY(drawing_id,version)
);
--;;
INSERT INTO session_version_basis
SELECT v.asset_id,v.version,a.session_id,m.seq FROM asset_versions v JOIN assets a ON v.kind=a.kind AND v.asset_id=a.id
JOIN session_messages m ON m.session_id=a.session_id AND m.kind='legacy' WHERE v.kind='drawing';
--;;
CREATE TRIGGER session_freeze_version AFTER INSERT ON asset_versions WHEN NEW.kind='drawing'
BEGIN
 INSERT INTO session_version_basis
 SELECT NEW.asset_id,NEW.version,a.session_id,COALESCE((SELECT MAX(seq) FROM session_messages WHERE session_id=a.session_id),0)
 FROM assets a WHERE a.kind='drawing' AND a.id=NEW.asset_id AND a.session_id IS NOT NULL;
END;
