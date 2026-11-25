CREATE TEMP TABLE t101_overlay_rollback_guard (value INTEGER CHECK (value = 0));
--;;
INSERT INTO t101_overlay_rollback_guard (value)
SELECT 1 FROM t101_overlay_evidence LIMIT 1;
--;;
DROP TABLE t101_overlay_rollback_guard;
--;;
DROP TABLE t101_overlay_evidence;
