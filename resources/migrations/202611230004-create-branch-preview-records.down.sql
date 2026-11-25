CREATE TEMP TABLE branch_preview_rollback_guard (value INTEGER CHECK (value = 0));
--;;
INSERT INTO branch_preview_rollback_guard (value)
SELECT 1 FROM branch_preview_records LIMIT 1;
--;;
DROP TABLE branch_preview_rollback_guard;
--;;
DROP TABLE branch_preview_records;
