CREATE TEMP TABLE input_source_rollback_guard (value INTEGER CHECK (value = 0));
--;;
INSERT INTO input_source_rollback_guard (value)
SELECT 1 FROM input_source_evidence LIMIT 1;
--;;
DROP TABLE input_source_rollback_guard;
--;;
DROP TABLE input_source_evidence;
