CREATE TABLE reimport_evidence (
  kind TEXT NOT NULL DEFAULT 'drawing' CHECK (kind = 'drawing'),
  drawing_id TEXT NOT NULL,
  version INTEGER NOT NULL CHECK (version >= 2),
  base_version INTEGER NOT NULL CHECK (base_version >= 1 AND version = base_version + 1),
  model_id TEXT NOT NULL,
  source_sha256 TEXT NOT NULL CHECK (length(source_sha256) = 64),
  source_bytes BLOB NOT NULL CHECK (length(source_bytes) <= 2097152),
  selection_json TEXT NOT NULL,
  changes_json TEXT NOT NULL,
  created_at TEXT NOT NULL,
  PRIMARY KEY (drawing_id, version),
  FOREIGN KEY (kind, drawing_id, version) REFERENCES asset_versions(kind, asset_id, version)
);
