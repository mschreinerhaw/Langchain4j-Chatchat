ALTER TABLE IF EXISTS mcp_ops_http_endpoint ADD COLUMN IF NOT EXISTS shared_gateway boolean DEFAULT FALSE NOT NULL;
