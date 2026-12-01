-- Apply to the ChatChat api database. Existing data is preserved.
CREATE TABLE IF NOT EXISTS agent_regression_semantic_profile (
    profile_key varchar(128) not null,
    connector_terms_json longtext not null,
    relation_rules_json longtext not null,
    primary key (profile_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS agent_tool_intent_binding (
    input_key varchar(128) not null,
    enabled boolean not null,
    local_tool_name_suffix varchar(128) not null,
    remote_tool_name varchar(128) not null,
    requested_tool_name varchar(128) not null,
    primary key (input_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS capability_registry (
    capability_id varchar(80) not null,
    current_version varchar(64) not null,
    lock_version bigint not null,
    service_id varchar(64) not null,
    status varchar(16) not null,
    tool_name varchar(256) not null,
    updated_at timestamp(6) not null,
    primary key (capability_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS capability_version (
    id varchar(160) not null,
    capability_id varchar(80) not null,
    content_hash varchar(64) not null,
    created_at timestamp(6) not null,
    manifest_json longtext not null,
    primary key (id),
    CONSTRAINT uk_capability_content_version UNIQUE (capability_id, content_hash)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS ds_python_environment_preference (
    id varchar(64) not null,
    asset_id varchar(64) not null,
    owner_id varchar(64) not null,
    revision bigint not null,
    tenant_id varchar(64) not null,
    primary key (id),
    CONSTRAINT uk_python_environment_preference_owner UNIQUE (tenant_id, owner_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS mcp_tool_runtime_capability (
    remote_tool_name varchar(128) not null,
    batch_execution boolean not null,
    template_execution boolean not null,
    primary key (remote_tool_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Match the current entity columns on databases initialized by earlier releases.
SET @chatchat_schema_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = 'ds_domain_skill' AND column_name = 'compilation_error'),
    'SELECT 1', 'ALTER TABLE ds_domain_skill ADD COLUMN compilation_error varchar(2000)');
PREPARE chatchat_schema_stmt FROM @chatchat_schema_sql;
EXECUTE chatchat_schema_stmt;
DEALLOCATE PREPARE chatchat_schema_stmt;

SET @chatchat_schema_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = 'ds_domain_skill' AND column_name = 'compilation_status'),
    'SELECT 1', 'ALTER TABLE ds_domain_skill ADD COLUMN compilation_status varchar(24)');
PREPARE chatchat_schema_stmt FROM @chatchat_schema_sql;
EXECUTE chatchat_schema_stmt;
DEALLOCATE PREPARE chatchat_schema_stmt;

SET @chatchat_schema_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = 'ds_domain_skill' AND column_name = 'native_metadata_json'),
    'SELECT 1', 'ALTER TABLE ds_domain_skill ADD COLUMN native_metadata_json longtext');
PREPARE chatchat_schema_stmt FROM @chatchat_schema_sql;
EXECUTE chatchat_schema_stmt;
DEALLOCATE PREPARE chatchat_schema_stmt;

SET @chatchat_schema_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = 'ds_domain_skill' AND column_name = 'native_source_id'),
    'SELECT 1', 'ALTER TABLE ds_domain_skill ADD COLUMN native_source_id varchar(64)');
PREPARE chatchat_schema_stmt FROM @chatchat_schema_sql;
EXECUTE chatchat_schema_stmt;
DEALLOCATE PREPARE chatchat_schema_stmt;

SET @chatchat_schema_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = 'ds_domain_skill' AND column_name = 'runtime_compilation_enabled'),
    'SELECT 1', 'ALTER TABLE ds_domain_skill ADD COLUMN runtime_compilation_enabled boolean');
PREPARE chatchat_schema_stmt FROM @chatchat_schema_sql;
EXECUTE chatchat_schema_stmt;
DEALLOCATE PREPARE chatchat_schema_stmt;

SET @chatchat_schema_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = 'ds_python_script' AND column_name = 'last_test_evidence_json'),
    'SELECT 1', 'ALTER TABLE ds_python_script ADD COLUMN last_test_evidence_json longtext');
PREPARE chatchat_schema_stmt FROM @chatchat_schema_sql;
EXECUTE chatchat_schema_stmt;
DEALLOCATE PREPARE chatchat_schema_stmt;
