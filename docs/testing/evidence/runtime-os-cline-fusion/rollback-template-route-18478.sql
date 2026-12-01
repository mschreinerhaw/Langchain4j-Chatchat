\set ON_ERROR_STOP on
BEGIN;

DO $rollback$
BEGIN
    IF current_database() <> 'runtime_os_g001_18478' THEN
        RAISE EXCEPTION 'This rollback requires the 18478 API database';
    END IF;

    UPDATE mcp_service_config
       SET base_url = 'http://mcp:8090/mcp'
     WHERE id = 'chatchat-mcp-server'
       AND base_url = 'http://stage-template-mcp:8090/mcp';

    IF NOT FOUND AND NOT EXISTS (
        SELECT 1
          FROM mcp_service_config
         WHERE id = 'chatchat-mcp-server'
           AND base_url = 'http://mcp:8090/mcp'
    ) THEN
        RAISE EXCEPTION 'The MCP route differs from both recorded values';
    END IF;
END
$rollback$;

COMMIT;
