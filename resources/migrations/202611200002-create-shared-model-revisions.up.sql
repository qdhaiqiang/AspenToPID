CREATE TABLE shared_model_revisions (
  drawing_id TEXT NOT NULL,
  version INTEGER NOT NULL CHECK (version >= 1),
  source_plan_id TEXT NOT NULL,
  draft_json TEXT NOT NULL,
  created_at TEXT NOT NULL,
  PRIMARY KEY (drawing_id, version)
);
