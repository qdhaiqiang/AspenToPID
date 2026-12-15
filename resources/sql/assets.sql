-- :name find-asset :? :1
SELECT *
FROM assets WHERE kind = :kind AND id = :id;

-- :name list-assets :? :*
SELECT id, kind, name, head_version, created_at, updated_at
FROM assets WHERE kind = :kind ORDER BY updated_at DESC, id;

-- :name create-asset! :! :n
INSERT INTO assets (id, kind, name, head_version, created_at, updated_at)
VALUES (:id, :kind, :name, 1, :created_at, :created_at);

-- :name advance-asset! :! :n
UPDATE assets SET head_version = head_version + 1, updated_at = :updated_at
WHERE kind = :kind AND id = :id AND head_version = :expected_version;

-- :name insert-version! :! :n
INSERT INTO asset_versions
  (asset_id, kind, version, parent_version, restored_from, message, snapshot_json, created_at)
VALUES
  (:id, :kind, :version, :parent_version, :restored_from, :message, :snapshot_json, :created_at);

-- :name find-version :? :1
SELECT version, parent_version, restored_from, message, snapshot_json, created_at
FROM asset_versions WHERE kind = :kind AND asset_id = :id AND version = :version;

-- :name list-versions :? :*
SELECT v.version, v.parent_version, v.restored_from, v.message, v.created_at,
       EXISTS (SELECT 1 FROM dxf_reviews r WHERE r.drawing_id = v.asset_id AND r.version = v.version AND v.kind = 'drawing') AS has_dxf_review,
       EXISTS (SELECT 1 FROM reimport_evidence e WHERE e.drawing_id = v.asset_id AND e.version = v.version AND v.kind = 'drawing') AS has_reimport_evidence
FROM asset_versions v WHERE v.kind = :kind AND v.asset_id = :id ORDER BY v.version DESC;

-- :name insert-dxf-review! :! :n
INSERT INTO dxf_reviews (drawing_id, version, base_version, file_sha256, reviewer, review_json, created_at)
VALUES (:drawing_id, :version, :base_version, :file_sha256, :reviewer, :review_json, :created_at);

-- :name find-dxf-review :? :1
SELECT drawing_id, version, base_version, file_sha256, reviewer, review_json, created_at
FROM dxf_reviews WHERE drawing_id = :drawing_id AND version = :version;

-- :name insert-drawing-evidence! :! :n
INSERT INTO drawing_evidence (drawing_id, version, evidence_json, created_at)
VALUES (:drawing_id, :version, :evidence_json, :created_at);

-- :name find-drawing-evidence :? :1
SELECT drawing_id, version, evidence_json, created_at
FROM drawing_evidence WHERE drawing_id = :drawing_id AND version = :version;

-- :name insert-model-migration-plan! :! :n
INSERT INTO model_migration_plans (id, drawing_id, base_version, assignments_json, created_at)
SELECT :id, :drawing_id, :base_version, :assignments_json, :created_at
WHERE EXISTS (SELECT 1 FROM assets WHERE kind = 'drawing' AND id = :drawing_id AND head_version = :base_version);

-- :name list-model-migration-plans :? :*
SELECT p.id, p.drawing_id, p.base_version, p.assignments_json, p.created_at,
       EXISTS (SELECT 1 FROM shared_model_revisions s WHERE s.drawing_id = p.drawing_id AND s.source_plan_id = p.id) AS migrated
FROM model_migration_plans p WHERE p.drawing_id = :drawing_id ORDER BY p.created_at DESC, p.id;

-- :name find-model-migration-plan :? :1
SELECT id, drawing_id, base_version, assignments_json, created_at
FROM model_migration_plans WHERE drawing_id = :drawing_id AND id = :id;

-- :name insert-shared-model-revision! :! :n
INSERT INTO shared_model_revisions (drawing_id, version, source_plan_id, draft_json, created_at)
VALUES (:drawing_id, :version, :source_plan_id, :draft_json, :created_at);

-- :name find-shared-model-revision :? :1
SELECT drawing_id, version, source_plan_id, draft_json, created_at
FROM shared_model_revisions WHERE drawing_id = :drawing_id AND version = :version;

-- :name insert-reimport-evidence! :! :n
INSERT INTO reimport_evidence
  (drawing_id, version, base_version, model_id, source_sha256, source_bytes, selection_json, changes_json, excluded_json, created_at)
VALUES
  (:drawing_id, :version, :base_version, :model_id, :source_sha256, :source_bytes, :selection_json, :changes_json, :excluded_json, :created_at);

-- :name find-reimport-evidence :? :1
SELECT drawing_id, version, base_version, model_id, source_sha256, source_bytes, selection_json, changes_json, excluded_json, created_at
FROM reimport_evidence WHERE drawing_id = :drawing_id AND version = :version;

-- :name insert-input-source-evidence! :! :n
INSERT OR IGNORE INTO input_source_evidence
  (drawing_id, version, page_id, source_sha256, source_format, source_bytes, created_at)
VALUES
  (:drawing_id, :version, :page_id, :source_sha256, :source_format, :source_bytes, :created_at);

-- :name find-input-source-evidence :? :1
SELECT drawing_id, version, page_id, source_sha256, source_format, source_bytes, created_at
FROM input_source_evidence WHERE drawing_id = :drawing_id AND version = :version AND page_id = :page_id;

-- :name list-input-source-pages :? :*
SELECT page_id FROM input_source_evidence WHERE drawing_id = :drawing_id AND version = :version ORDER BY page_id;

-- :name insert-t101-overlay-evidence! :! :n
INSERT OR IGNORE INTO t101_overlay_evidence
  (drawing_id, source_sha256, source_bytes, created_at)
VALUES (:drawing_id, :source_sha256, :source_bytes, :created_at);

-- :name find-t101-overlay-evidence :? :1
SELECT drawing_id, source_sha256, source_bytes, created_at FROM t101_overlay_evidence
WHERE drawing_id = :drawing_id AND source_sha256 = :source_sha256;

-- :name insert-branch-preview-record! :! :n
INSERT OR IGNORE INTO branch_preview_records (id, drawing_id, base_version, page_id, name, events_json, events_sha256, candidate_json, candidate_sha256, replay_version, created_at)
SELECT :id, :drawing_id, :base_version, :page_id, :name, :events_json, :events_sha256, :candidate_json, :candidate_sha256, :replay_version, :created_at
WHERE EXISTS (SELECT 1 FROM assets WHERE kind = 'drawing' AND id = :drawing_id AND head_version = :base_version);

-- :name find-branch-preview-record :? :1
SELECT id, drawing_id, base_version, page_id, name, events_json, events_sha256, candidate_json, candidate_sha256, replay_version, created_at
FROM branch_preview_records WHERE id = :id;

-- :name list-branch-preview-records :? :*
SELECT id, drawing_id, base_version, page_id, name, created_at
FROM branch_preview_records WHERE drawing_id = :drawing_id ORDER BY created_at DESC, id;
-- :name insert-cad-export-baseline! :! :n
INSERT INTO cad_export_baselines (id, drawing_id, version, rendered_json, rendered_sha256, created_at)
VALUES (:id, :drawing_id, :version, :rendered_json, :rendered_sha256, :created_at)

-- :name find-cad-export-baseline :? :1
SELECT id, drawing_id, version, rendered_json, rendered_sha256 FROM cad_export_baselines WHERE id = :id
