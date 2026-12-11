ALTER TABLE agent_task_latest ADD COLUMN IF NOT EXISTS analysis_started_at TIMESTAMP(6) WITH TIME ZONE;

ALTER TABLE agent_task_latest ADD COLUMN IF NOT EXISTS analysis_deadline_at TIMESTAMP(6) WITH TIME ZONE;
