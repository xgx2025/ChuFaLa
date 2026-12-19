ALTER TABLE ai_message ADD COLUMN generation_status VARCHAR(16) NOT NULL DEFAULT 'COMPLETED';
ALTER TABLE plan_history ADD COLUMN task_id CHAR(36) NULL, ADD UNIQUE KEY uk_plan_task (task_id);
