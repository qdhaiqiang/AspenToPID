CREATE TABLE engineering_knowledge (
  entry_id TEXT NOT NULL,
  revision INTEGER NOT NULL CHECK (revision > 1),
  record_json TEXT NOT NULL,
  PRIMARY KEY(entry_id, revision)
);
--;;
CREATE TRIGGER engineering_knowledge_no_update BEFORE UPDATE ON engineering_knowledge
BEGIN SELECT RAISE(ABORT, 'immutable knowledge version'); END;
--;;
CREATE TRIGGER engineering_knowledge_no_delete BEFORE DELETE ON engineering_knowledge
BEGIN SELECT RAISE(ABORT, 'immutable knowledge version'); END;
