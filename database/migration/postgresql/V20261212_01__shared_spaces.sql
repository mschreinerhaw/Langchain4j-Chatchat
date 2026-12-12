CREATE TABLE IF NOT EXISTS runtime_shared_space (
    id VARCHAR(36) PRIMARY KEY,
    tenant_id VARCHAR(128) NOT NULL,
    workspace_id VARCHAR(64) NOT NULL UNIQUE REFERENCES runtime_user_workspace(id),
    name VARCHAR(100) NOT NULL,
    archived BOOLEAN NOT NULL DEFAULT FALSE,
    UNIQUE (tenant_id, name)
);
CREATE TABLE IF NOT EXISTS runtime_shared_space_member (
    space_id VARCHAR(36) NOT NULL REFERENCES runtime_shared_space(id),
    user_id VARCHAR(128) NOT NULL,
    access_level VARCHAR(10) NOT NULL CHECK (access_level IN ('READER','EDITOR')),
    PRIMARY KEY (space_id, user_id)
);
CREATE INDEX IF NOT EXISTS runtime_shared_space_member_user_idx ON runtime_shared_space_member (user_id);
DO $$
DECLARE app_owner TEXT;
BEGIN
    SELECT tableowner INTO app_owner FROM pg_tables
    WHERE schemaname=current_schema() AND tablename='runtime_user_workspace';
    IF app_owner IS NOT NULL THEN
        EXECUTE format('ALTER TABLE runtime_shared_space OWNER TO %I', app_owner);
        EXECUTE format('ALTER TABLE runtime_shared_space_member OWNER TO %I', app_owner);
    END IF;
END $$;
