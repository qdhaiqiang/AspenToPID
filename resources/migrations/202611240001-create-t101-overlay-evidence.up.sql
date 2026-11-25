CREATE TABLE t101_overlay_evidence (
  kind TEXT NOT NULL DEFAULT 'drawing' CHECK (kind = 'drawing'),
  drawing_id TEXT NOT NULL,
  source_sha256 TEXT NOT NULL CHECK (length(source_sha256) = 64),
  source_bytes BLOB NOT NULL CHECK (length(source_bytes) BETWEEN 1 AND 2097152),
  created_at TEXT NOT NULL,
  PRIMARY KEY (drawing_id, source_sha256),
  FOREIGN KEY (kind, drawing_id) REFERENCES assets(kind, id)
);
--;;
CREATE TRIGGER t101_overlay_evidence_no_update BEFORE UPDATE ON t101_overlay_evidence
BEGIN SELECT RAISE(ABORT, 'overlay evidence is immutable'); END;
--;;
CREATE TRIGGER t101_overlay_evidence_no_delete BEFORE DELETE ON t101_overlay_evidence
BEGIN SELECT RAISE(ABORT, 'overlay evidence is immutable'); END;
