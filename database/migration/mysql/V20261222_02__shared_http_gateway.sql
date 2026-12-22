SET @shared_gateway_ddl = IF(EXISTS(SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='mcp_ops_http_endpoint')
    AND NOT EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='mcp_ops_http_endpoint' AND column_name='shared_gateway'),
    'ALTER TABLE mcp_ops_http_endpoint ADD COLUMN shared_gateway BIT DEFAULT FALSE NOT NULL', 'SELECT 1');
PREPARE shared_gateway_stmt FROM @shared_gateway_ddl;
EXECUTE shared_gateway_stmt;
DEALLOCATE PREPARE shared_gateway_stmt;
