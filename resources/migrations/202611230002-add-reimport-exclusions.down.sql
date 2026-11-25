CREATE TEMP TABLE reimport_exclusion_rollback_guard (value INTEGER CHECK (value = 0));
--;;
INSERT INTO reimport_exclusion_rollback_guard (value)
SELECT 1 FROM reimport_evidence WHERE excluded_json IS NOT NULL LIMIT 1;
--;;
DROP TABLE reimport_exclusion_rollback_guard;
--;;
ALTER TABLE reimport_evidence DROP COLUMN excluded_json;
