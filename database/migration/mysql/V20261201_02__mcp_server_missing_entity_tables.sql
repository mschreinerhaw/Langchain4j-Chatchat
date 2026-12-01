-- Apply to the ChatChat mcp-server database. Existing data is preserved.
CREATE TABLE IF NOT EXISTS chunk_type_rule (
    id bigint NOT NULL AUTO_INCREMENT,
    chunk_type varchar(50) not null,
    created_at bigint,
    enabled boolean,
    keywords longtext,
    pattern longtext,
    priority integer,
    updated_at bigint,
    version integer,
    weight integer,
    primary key (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS kb_document_business_category (
    id varchar(64) not null,
    builtin boolean not null,
    code varchar(64) not null,
    created_at timestamp(6) not null,
    description varchar(500),
    name varchar(120) not null,
    sort_order integer not null,
    updated_at timestamp(6) not null,
    primary key (id),
    INDEX idx_kb_document_category_sort (sort_order, name),
    CONSTRAINT uk_kb_document_category_code UNIQUE (code),
    CONSTRAINT uk_kb_document_category_name UNIQUE (name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS knowledge_ir_unit (
    id bigint NOT NULL AUTO_INCREMENT,
    active boolean,
    applicable_intents_json longtext,
    compact_representation longtext not null,
    constraints_json longtext,
    created_at bigint,
    document_id varchar(160) not null,
    domain varchar(200),
    knowledge_id varchar(160) not null,
    knowledge_type varchar(40) not null,
    owner_user_id varchar(100),
    permission_roles longtext,
    relevance double,
    required_inputs_json longtext,
    rules_json longtext,
    search_text longtext not null,
    semantic_description longtext,
    source_chunk_id varchar(200),
    source_citation longtext,
    source_document_name varchar(500),
    source_id varchar(200),
    source_section longtext,
    tags_json longtext,
    tenant_id varchar(100) not null,
    title longtext,
    updated_at bigint,
    version varchar(80),
    visibility varchar(20),
    primary key (id),
    INDEX idx_knowledge_ir_document (document_id, active),
    INDEX idx_knowledge_ir_tenant_type (tenant_id, knowledge_type, active),
    CONSTRAINT uk_knowledge_ir_doc_unit UNIQUE (document_id, knowledge_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS mcp_admin_menu_grant (
    id varchar(64) not null,
    created_at timestamp(6) not null,
    granted_by varchar(128) not null,
    menu_key varchar(128) not null,
    username varchar(128) not null,
    primary key (id),
    CONSTRAINT uk_mcp_admin_menu_user UNIQUE (username, menu_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS mcp_python_managed_cancellation (
    id varchar(64) not null,
    fencing_token bigint not null,
    manifest_json longtext not null,
    operation_id varchar(128) not null,
    receipt_json longtext not null,
    primary key (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS mcp_python_managed_fence (
    id varchar(64) not null,
    fencing_token bigint not null,
    owner_id varchar(128) not null,
    run_id varchar(128) not null,
    task_id varchar(128) not null,
    tenant_id varchar(128) not null,
    primary key (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS mcp_python_managed_operation (
    id varchar(64) not null,
    attempt_number integer not null,
    budget_reservation_ref varchar(256) not null,
    cancel_requested boolean not null,
    cleanup_failed boolean not null,
    code_hash varchar(64) not null,
    container_name varchar(64) not null,
    container_started_at timestamp(6),
    created_at timestamp(6) not null,
    deadline_at timestamp(6) not null,
    environment_id varchar(64) not null,
    environment_version integer not null,
    executor_stopped boolean not null,
    exit_code integer,
    failure varchar(2000),
    fencing_token bigint not null,
    image_digest varchar(71) not null,
    manifest_hash varchar(64),
    operation_id varchar(128) not null,
    owner_id varchar(128) not null,
    request_hash varchar(64) not null,
    revision bigint not null,
    run_id varchar(128) not null,
    status varchar(32) not null,
    task_id varchar(128) not null,
    tenant_id varchar(128) not null,
    timeout_seconds integer not null,
    updated_at timestamp(6) not null,
    workspace_path varchar(2000) not null,
    primary key (id),
    INDEX idx_mcp_python_managed_pending (status, updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS mcp_tool_release (
    id varchar(64) not null,
    actor_id varchar(64) not null,
    binding_id varchar(64),
    created_at timestamp(6) not null,
    definition_json longtext not null,
    description longtext,
    input_schema_json longtext not null,
    kind varchar(64) not null,
    logical_id varchar(64) not null,
    output_schema_json longtext not null,
    published_at timestamp(6),
    release_number integer not null,
    state varchar(24) not null,
    tenant_id varchar(64) not null,
    test_evidence_json longtext,
    title varchar(256) not null,
    version bigint,
    primary key (id),
    CONSTRAINT uk_tool_release_logical_version UNIQUE (logical_id, release_number),
    INDEX ix_tool_release_tenant (tenant_id, created_at DESC),
    INDEX ix_tool_release_state (state)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS query_expand_rule (
    id bigint NOT NULL AUTO_INCREMENT,
    created_at bigint,
    enabled boolean,
    expand_words longtext,
    intent varchar(50),
    priority integer,
    source_word varchar(100),
    updated_at bigint,
    version integer,
    weight integer,
    primary key (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS query_intent_rule (
    id bigint NOT NULL AUTO_INCREMENT,
    created_at bigint,
    enabled boolean,
    intent varchar(50) not null,
    keywords longtext,
    name varchar(100),
    priority integer,
    regex longtext,
    updated_at bigint,
    version integer,
    weight integer,
    primary key (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS rule_version (
    id bigint NOT NULL AUTO_INCREMENT,
    active boolean,
    created_at bigint,
    type varchar(50) not null,
    updated_at bigint,
    version integer,
    primary key (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS search_feedback (
    id bigint NOT NULL AUTO_INCREMENT,
    chunk_id varchar(120),
    chunk_text longtext,
    created_at bigint,
    doc_id varchar(100),
    feedback_type varchar(100),
    positive boolean,
    query_text varchar(500) not null,
    user_id varchar(100),
    primary key (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS semantic_lexicon_entry (
    id bigint NOT NULL AUTO_INCREMENT,
    aliases longtext,
    builtin boolean,
    category varchar(50),
    created_at bigint,
    domain varchar(50),
    enabled boolean,
    language varchar(20),
    mapped_term varchar(120),
    normalized_term varchar(120) not null,
    priority integer,
    term varchar(120) not null,
    updated_at bigint,
    version integer,
    weight integer,
    primary key (id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- Match the current entity columns on databases initialized by earlier releases.
SET @chatchat_schema_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = 'mcp_sql_template' AND column_name = 'author_id'),
    'SELECT 1', 'ALTER TABLE mcp_sql_template ADD COLUMN author_id varchar(64)');
PREPARE chatchat_schema_stmt FROM @chatchat_schema_sql;
EXECUTE chatchat_schema_stmt;
DEALLOCATE PREPARE chatchat_schema_stmt;

SET @chatchat_schema_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = 'mcp_sql_template' AND column_name = 'author_tenant_id'),
    'SELECT 1', 'ALTER TABLE mcp_sql_template ADD COLUMN author_tenant_id varchar(64)');
PREPARE chatchat_schema_stmt FROM @chatchat_schema_sql;
EXECUTE chatchat_schema_stmt;
DEALLOCATE PREPARE chatchat_schema_stmt;

SET @chatchat_schema_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = 'mcp_sql_template' AND column_name = 'authoring_source_json'),
    'SELECT 1', 'ALTER TABLE mcp_sql_template ADD COLUMN authoring_source_json longtext');
PREPARE chatchat_schema_stmt FROM @chatchat_schema_sql;
EXECUTE chatchat_schema_stmt;
DEALLOCATE PREPARE chatchat_schema_stmt;

SET @chatchat_schema_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = 'mcp_sql_template' AND column_name = 'draft_request_digest'),
    'SELECT 1', 'ALTER TABLE mcp_sql_template ADD COLUMN draft_request_digest varchar(64)');
PREPARE chatchat_schema_stmt FROM @chatchat_schema_sql;
EXECUTE chatchat_schema_stmt;
DEALLOCATE PREPARE chatchat_schema_stmt;

SET @chatchat_schema_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = 'mcp_sql_template' AND column_name = 'publication_group_id'),
    'SELECT 1', 'ALTER TABLE mcp_sql_template ADD COLUMN publication_group_id varchar(64)');
PREPARE chatchat_schema_stmt FROM @chatchat_schema_sql;
EXECUTE chatchat_schema_stmt;
DEALLOCATE PREPARE chatchat_schema_stmt;

SET @chatchat_schema_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = 'mcp_sql_template' AND column_name = 'publication_lock'),
    'SELECT 1', 'ALTER TABLE mcp_sql_template ADD COLUMN publication_lock bigint');
PREPARE chatchat_schema_stmt FROM @chatchat_schema_sql;
EXECUTE chatchat_schema_stmt;
DEALLOCATE PREPARE chatchat_schema_stmt;

SET @chatchat_schema_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = 'mcp_sql_template' AND column_name = 'publication_state'),
    'SELECT 1', 'ALTER TABLE mcp_sql_template ADD COLUMN publication_state varchar(24)');
PREPARE chatchat_schema_stmt FROM @chatchat_schema_sql;
EXECUTE chatchat_schema_stmt;
DEALLOCATE PREPARE chatchat_schema_stmt;

SET @chatchat_schema_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = 'mcp_sql_template' AND column_name = 'publication_version'),
    'SELECT 1', 'ALTER TABLE mcp_sql_template ADD COLUMN publication_version integer');
PREPARE chatchat_schema_stmt FROM @chatchat_schema_sql;
EXECUTE chatchat_schema_stmt;
DEALLOCATE PREPARE chatchat_schema_stmt;

SET @chatchat_schema_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = 'mcp_sql_template' AND column_name = 'released_capability_id'),
    'SELECT 1', 'ALTER TABLE mcp_sql_template ADD COLUMN released_capability_id varchar(64)');
PREPARE chatchat_schema_stmt FROM @chatchat_schema_sql;
EXECUTE chatchat_schema_stmt;
DEALLOCATE PREPARE chatchat_schema_stmt;

SET @chatchat_schema_sql = IF(
    EXISTS (SELECT 1 FROM information_schema.columns
             WHERE table_schema = DATABASE() AND table_name = 'mcp_sql_template' AND column_name = 'sql_test_evidence_json'),
    'SELECT 1', 'ALTER TABLE mcp_sql_template ADD COLUMN sql_test_evidence_json longtext');
PREPARE chatchat_schema_stmt FROM @chatchat_schema_sql;
EXECUTE chatchat_schema_stmt;
DEALLOCATE PREPARE chatchat_schema_stmt;
