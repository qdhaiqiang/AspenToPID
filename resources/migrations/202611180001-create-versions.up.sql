CREATE TABLE assets (
  id TEXT NOT NULL,
  kind TEXT NOT NULL CHECK (kind IN ('drawing', 'library')),
  name TEXT NOT NULL,
  head_version INTEGER NOT NULL CHECK (head_version >= 1),
  created_at TEXT NOT NULL,
  updated_at TEXT NOT NULL,
  PRIMARY KEY (kind, id)
);

--;;
CREATE TABLE asset_versions (
  asset_id TEXT NOT NULL,
  kind TEXT NOT NULL,
  version INTEGER NOT NULL CHECK (version >= 1),
  parent_version INTEGER,
  restored_from INTEGER,
  message TEXT NOT NULL,
  snapshot_json TEXT NOT NULL,
  created_at TEXT NOT NULL,
  PRIMARY KEY (kind, asset_id, version),
  FOREIGN KEY (kind, asset_id) REFERENCES assets(kind, id)
);

--;;
CREATE INDEX asset_versions_history ON asset_versions (kind, asset_id, version DESC);
