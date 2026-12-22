SET @session_config_json_ddl = IF(EXISTS(SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='mcp_ops_http_endpoint')
    AND NOT EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='mcp_ops_http_endpoint' AND column_name='session_config_json'),
    'ALTER TABLE mcp_ops_http_endpoint ADD COLUMN session_config_json LONGTEXT NULL', 'SELECT 1');
PREPARE session_config_json_stmt FROM @session_config_json_ddl;
EXECUTE session_config_json_stmt;
DEALLOCATE PREPARE session_config_json_stmt;
