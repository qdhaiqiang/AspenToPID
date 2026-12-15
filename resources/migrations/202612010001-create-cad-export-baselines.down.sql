CREATE TEMP TABLE cad_export_rollback_guard (value INTEGER CHECK (value = 0));
--;;
INSERT INTO cad_export_rollback_guard (value) SELECT 1 FROM cad_export_baselines LIMIT 1;
--;;
DROP TABLE cad_export_rollback_guard;
--;;
DROP TABLE cad_export_baselines;
