-- Stores private stage outcomes separately from public task event fragments.
CREATE TABLE IF NOT EXISTS agent_stage_checkpoint (
    id VARCHAR(192) NOT NULL PRIMARY KEY,
    status VARCHAR(40) NOT NULL,
    result_type VARCHAR(250),
    result_json LONGTEXT,
    presentation VARCHAR(1200)
);
