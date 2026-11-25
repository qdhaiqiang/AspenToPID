CREATE TABLE dxf_reviews (
  drawing_id TEXT NOT NULL,
  version INTEGER NOT NULL,
  base_version INTEGER NOT NULL,
  file_sha256 TEXT NOT NULL,
  reviewer TEXT,
  review_json TEXT NOT NULL,
  created_at TEXT NOT NULL,
  PRIMARY KEY (drawing_id, version)
);
