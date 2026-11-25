CREATE TABLE model_migration_plans (
  id TEXT PRIMARY KEY,
  drawing_id TEXT NOT NULL,
  base_version INTEGER NOT NULL CHECK (base_version >= 1),
  assignments_json TEXT NOT NULL,
  created_at TEXT NOT NULL
);

--;;
CREATE INDEX model_migration_plans_drawing ON model_migration_plans (drawing_id, created_at DESC, id);
