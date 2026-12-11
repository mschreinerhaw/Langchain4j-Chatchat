SET @analysis_deadline_ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'agent_task_latest' AND column_name = 'analysis_started_at'), 'SELECT 1', 'ALTER TABLE agent_task_latest ADD COLUMN analysis_started_at DATETIME(6) NULL');
PREPARE analysis_deadline_stmt FROM @analysis_deadline_ddl;
EXECUTE analysis_deadline_stmt;
DEALLOCATE PREPARE analysis_deadline_stmt;

SET @analysis_deadline_ddl = IF(EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'agent_task_latest' AND column_name = 'analysis_deadline_at'), 'SELECT 1', 'ALTER TABLE agent_task_latest ADD COLUMN analysis_deadline_at DATETIME(6) NULL');
PREPARE analysis_deadline_stmt FROM @analysis_deadline_ddl;
EXECUTE analysis_deadline_stmt;
DEALLOCATE PREPARE analysis_deadline_stmt;
