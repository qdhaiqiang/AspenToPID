CREATE TABLE design_review_events (
  kind TEXT NOT NULL DEFAULT 'drawing' CHECK (kind = 'drawing'),
  drawing_id TEXT NOT NULL, version INTEGER NOT NULL,
  seq INTEGER NOT NULL CHECK (seq > 0),
  record_json TEXT NOT NULL CHECK (json_valid(record_json)),
  PRIMARY KEY (drawing_id,version,seq),
  FOREIGN KEY (kind,drawing_id,version) REFERENCES asset_versions(kind,asset_id,version)
);
--;;
CREATE TRIGGER design_review_no_update BEFORE UPDATE ON design_review_events
BEGIN SELECT RAISE(ABORT, 'immutable drawing review'); END;
--;;
CREATE TRIGGER design_review_no_delete BEFORE DELETE ON design_review_events
BEGIN SELECT RAISE(ABORT, 'immutable drawing review'); END;
