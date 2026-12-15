CREATE TABLE cad_export_baselines (
  id TEXT PRIMARY KEY,
  kind TEXT NOT NULL DEFAULT 'drawing' CHECK (kind = 'drawing'),
  drawing_id TEXT NOT NULL,
  version INTEGER NOT NULL CHECK (version >= 1),
  rendered_json TEXT NOT NULL,
  rendered_sha256 TEXT NOT NULL CHECK (length(rendered_sha256) = 64),
  created_at TEXT NOT NULL,
  FOREIGN KEY (kind, drawing_id, version) REFERENCES asset_versions(kind, asset_id, version)
);
--;;
CREATE INDEX cad_export_baselines_drawing ON cad_export_baselines (drawing_id, version);
--;;
CREATE TRIGGER cad_export_baselines_no_update BEFORE UPDATE ON cad_export_baselines
BEGIN SELECT RAISE(ABORT, 'CAD export baseline is immutable'); END;
--;;
CREATE TRIGGER cad_export_baselines_no_delete BEFORE DELETE ON cad_export_baselines
BEGIN SELECT RAISE(ABORT, 'CAD export baseline is immutable'); END;
