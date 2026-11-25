CREATE TABLE branch_preview_records (
  id TEXT PRIMARY KEY,
  drawing_id TEXT NOT NULL,
  base_version INTEGER NOT NULL CHECK (base_version >= 1),
  page_id TEXT NOT NULL,
  name TEXT NOT NULL,
  events_json TEXT NOT NULL,
  events_sha256 TEXT NOT NULL,
  candidate_json TEXT NOT NULL,
  candidate_sha256 TEXT NOT NULL,
  replay_version TEXT NOT NULL,
  created_at TEXT NOT NULL
);
--;;
CREATE INDEX branch_preview_records_drawing ON branch_preview_records (drawing_id, created_at DESC, id);
