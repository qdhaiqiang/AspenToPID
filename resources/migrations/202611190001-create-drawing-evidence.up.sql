CREATE TABLE drawing_evidence (
  drawing_id TEXT NOT NULL,
  version INTEGER NOT NULL,
  evidence_json TEXT NOT NULL,
  created_at TEXT NOT NULL,
  PRIMARY KEY (drawing_id, version)
);
