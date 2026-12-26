BEGIN;
CREATE TABLE IF NOT EXISTS mcp_browser_asset (
 id varchar(36) PRIMARY KEY, config text NOT NULL, credentials text NOT NULL,
 revision bigint NOT NULL DEFAULT 1
);
CREATE TABLE IF NOT EXISTS mcp_browser_template (
 id varchar(36) PRIMARY KEY, asset_id varchar(36) NOT NULL REFERENCES mcp_browser_asset(id),
 config text NOT NULL, revision bigint NOT NULL DEFAULT 1
);
CREATE TABLE IF NOT EXISTS mcp_browser_audit (
 id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY, at_time timestamptz DEFAULT now(),
 actor text NOT NULL, template_id text NOT NULL, action text NOT NULL, outcome text NOT NULL
);
COMMIT;
