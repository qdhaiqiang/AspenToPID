CREATE TEMP TABLE review_rollback_guard (value INTEGER CHECK (value = 0));
--;;
INSERT INTO review_rollback_guard (value) SELECT 1 FROM design_review_events LIMIT 1;
--;;
DROP TABLE review_rollback_guard;
--;;
DROP TABLE design_review_events;
