CREATE TABLE input_source_evidence (
  kind TEXT NOT NULL DEFAULT 'drawing' CHECK (kind = 'drawing'),
  drawing_id TEXT NOT NULL,
  version INTEGER NOT NULL CHECK (version >= 1),
  page_id TEXT NOT NULL,
  source_sha256 TEXT NOT NULL CHECK (length(source_sha256) = 64),
  source_format TEXT NOT NULL CHECK (source_format IN ('contract-json','flowsheet-json','legacy-t101-json')),
  source_bytes BLOB NOT NULL CHECK (length(source_bytes) BETWEEN 1 AND 2097152),
  created_at TEXT NOT NULL,
  PRIMARY KEY (drawing_id, version, page_id),
  FOREIGN KEY (kind, drawing_id, version) REFERENCES asset_versions(kind, asset_id, version)
);
--;;
CREATE TRIGGER input_source_evidence_no_update BEFORE UPDATE ON input_source_evidence
BEGIN SELECT RAISE(ABORT, 'input source evidence is immutable'); END;
--;;
CREATE TRIGGER input_source_evidence_no_delete BEFORE DELETE ON input_source_evidence
BEGIN SELECT RAISE(ABORT, 'input source evidence is immutable'); END;
