CREATE TEMP TABLE knowledge_rollback_guard (value INTEGER CHECK (value = 0));
--;;
INSERT INTO knowledge_rollback_guard (value) SELECT 1 FROM engineering_knowledge LIMIT 1;
--;;
DROP TABLE knowledge_rollback_guard;
--;;
DROP TABLE engineering_knowledge;
