SET @workday_ddl = IF(EXISTS(SELECT 1 FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='mcp_market_trading_day')
    AND NOT EXISTS(SELECT 1 FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='mcp_market_trading_day' AND column_name='workday'),
    'ALTER TABLE mcp_market_trading_day ADD COLUMN workday BIT NULL', 'SELECT 1');
PREPARE workday_stmt FROM @workday_ddl;
EXECUTE workday_stmt;
DEALLOCATE PREPARE workday_stmt;
