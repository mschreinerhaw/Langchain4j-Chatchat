-- Apply to the ChatChat mcp-server database. Existing data is preserved.
BEGIN;
ALTER TABLE mcp_sql_template ADD COLUMN IF NOT EXISTS author_id varchar(64);
ALTER TABLE mcp_sql_template ADD COLUMN IF NOT EXISTS author_tenant_id varchar(64);
ALTER TABLE mcp_sql_template ADD COLUMN IF NOT EXISTS authoring_source_json text;
ALTER TABLE mcp_sql_template ADD COLUMN IF NOT EXISTS draft_request_digest varchar(64);
ALTER TABLE mcp_sql_template ADD COLUMN IF NOT EXISTS publication_group_id varchar(64);
ALTER TABLE mcp_sql_template ADD COLUMN IF NOT EXISTS publication_lock bigint;
ALTER TABLE mcp_sql_template ADD COLUMN IF NOT EXISTS publication_state varchar(24);
ALTER TABLE mcp_sql_template ADD COLUMN IF NOT EXISTS publication_version integer;
ALTER TABLE mcp_sql_template ADD COLUMN IF NOT EXISTS released_capability_id varchar(64);
ALTER TABLE mcp_sql_template ADD COLUMN IF NOT EXISTS sql_test_evidence_json text;
COMMIT;
