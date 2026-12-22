
    create table mcp_admin_user (
        enabled bit not null,
        password_iterations integer not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        password_algorithm varchar(64) not null,
        username varchar(128) not null,
        password_salt varchar(256) not null,
        password_hash varchar(512) not null,
        primary key (username)
    ) engine=InnoDB;

    create table mcp_api_service_config (
        cache_enabled bit not null,
        cache_ttl_seconds integer not null,
        enabled bit not null,
        timeout_ms integer not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        method varchar(16),
        category_id varchar(64),
        gateway_id varchar(64),
        id varchar(64) not null,
        business_group varchar(128),
        tool_name varchar(128) not null,
        business_group_name varchar(200),
        title varchar(200) not null,
        business_group_description varchar(1000),
        description varchar(2000),
        url_template varchar(2000),
        body_template longtext,
        capability_spec_json longtext,
        dependency_spec_json longtext,
        governance_json longtext,
        headers_json longtext,
        input_schema_json longtext,
        output_schema_json longtext,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_authorization_role (
        created_at datetime(6) not null,
        synced_at datetime(6) not null,
        updated_at datetime(6) not null,
        id varchar(64) not null,
        role_type varchar(64),
        source varchar(64) not null,
        status varchar(64),
        tenant_id varchar(64),
        role_code varchar(128),
        role_name varchar(200),
        primary key (id)
    ) engine=InnoDB;

    -- migration-optional
    create table mcp_api_service_category (
        enabled bit not null,
        sort_order integer not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        id varchar(64) not null,
        code varchar(128) not null unique,
        name varchar(200) not null,
        description varchar(1000),
        keywords_json longtext,
        primary key (id)
    ) engine=InnoDB;

    -- migration-optional
    create table mcp_data_query_category (
        enabled bit not null,
        sort_order integer not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        id varchar(64) not null,
        code varchar(128) not null unique,
        domain varchar(128) not null,
        name varchar(200) not null,
        description varchar(1000),
        keywords_json longtext,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_business_category (
        enabled bit not null,
        sort_order integer not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        id varchar(64) not null,
        code varchar(128) not null,
        domain varchar(128) not null,
        name varchar(200) not null,
        description varchar(1000),
        keywords_json longtext,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_capability (
        enabled bit not null,
        created_at datetime(6) not null,
        id bigint not null auto_increment,
        updated_at datetime(6) not null,
        capability_type varchar(32) not null,
        provider_type varchar(32) not null,
        capability_code varchar(64) not null,
        capability_name varchar(128) not null,
        provider_module varchar(128),
        description varchar(1000),
        primary key (id)
    ) engine=InnoDB;

    create table mcp_database_query_cache_config (
        cache_empty_results bit not null,
        cache_error_results bit not null,
        default_ttl_seconds integer not null,
        enabled bit not null,
        max_entry_kb integer not null,
        max_rows integer not null,
        updated_at datetime(6) not null,
        id varchar(64) not null,
        key_strategy varchar(64) not null,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_database_query_config (
        cache_enabled bit,
        cache_ttl_seconds integer,
        enabled bit not null,
        max_rows integer not null,
        rating float(53) not null,
        reload_drivers bit not null,
        timeout_seconds integer,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        usage_count bigint not null,
        cache_storage varchar(32),
        risk_level varchar(32),
        category_id varchar(64),
        database_type varchar(64),
        datasource_id varchar(64),
        id varchar(64) not null,
        business_group varchar(128),
        capability_category varchar(128),
        domain varchar(128),
        owner varchar(128),
        template_intent varchar(128),
        tool_name varchar(128) not null,
        business_group_name varchar(200),
        title varchar(200) not null,
        driver_class varchar(500),
        username varchar(500),
        business_group_description varchar(1000),
        business_scope varchar(1000),
        description varchar(1000),
        password varchar(1000),
        jdbc_url varchar(2000),
        capabilities_json longtext,
        governance_json longtext,
        implementation_steps longtext,
        index_tags_json longtext,
        input_schema_json longtext,
        routing_labels_json longtext,
        sql_steps_json longtext,
        sql_template longtext not null,
        tags_json longtext,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_external_service (
        enabled bit not null,
        discovered_at datetime(6),
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        id varchar(64) not null,
        workflow_id varchar(64) not null,
        parent_tool_name varchar(128) not null,
        name varchar(200) not null,
        endpoint varchar(2000) not null,
        authorization_header varchar(2000),
        templates_json longtext,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_execution_target (
        enabled bit not null,
        priority integer not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        asset_type varchar(32) not null,
        environment varchar(32),
        selector_type varchar(32) not null,
        id varchar(64) not null,
        target_key varchar(128) not null,
        name varchar(200) not null,
        selector_value varchar(300) not null,
        description varchar(1200),
        labels_json longtext,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_financial_query_cache_config (
        enabled bit not null,
        fallback_to_rocks_db bit not null,
        max_entry_kb integer not null,
        single_flight_grace_ms bigint not null,
        ttl_seconds bigint not null,
        updated_at datetime(6) not null,
        storage varchar(16) not null,
        id varchar(64) not null,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_livedata_config (
        cache_enabled bit not null,
        cache_ttl_seconds integer not null,
        enabled bit not null,
        expose_ams_token_parameter bit not null,
        include_unpublished_as_disabled bit not null,
        login_enabled bit not null,
        login_timeout_ms integer not null,
        max_apis integer not null,
        overwrite_existing bit not null,
        published_state integer not null,
        session_ttl_seconds integer not null,
        timeout_ms integer not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        datasource_id varchar(64),
        gateway_id varchar(64),
        id varchar(64) not null,
        tool_name_prefix varchar(80),
        default_namespace varchar(100),
        login_id varchar(200),
        table_name varchar(200),
        ams_token varchar(500),
        login_path varchar(500),
        login_pwd varchar(500),
        service_path_template varchar(500),
        service_base_url varchar(1000),
        primary key (id)
    ) engine=InnoDB;

    create table mcp_login_audit_log (
        created_at datetime(6) not null,
        result varchar(32) not null,
        action_name varchar(64) not null,
        id varchar(64) not null,
        ip_address varchar(128),
        mac_address varchar(128),
        username varchar(128),
        user_agent varchar(1000),
        detail varchar(4000),
        primary key (id)
    ) engine=InnoDB;

    create table mcp_metadata_domain (
        enabled bit not null,
        priority integer not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        code varchar(64) not null,
        id varchar(64) not null,
        name varchar(128) not null,
        description varchar(1000),
        primary key (id)
    ) engine=InnoDB;

    create table mcp_metadata_governance_policy (
        enabled bit not null,
        created_at datetime(6) not null,
        revision bigint not null,
        updated_at datetime(6) not null,
        id varchar(64) not null,
        code varchar(128) not null,
        policy_json longtext not null,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_metadata_scenario (
        enabled bit not null,
        fallback_scenario bit not null,
        priority integer not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        code varchar(64) not null,
        domain_id varchar(64),
        id varchar(64) not null,
        name varchar(128) not null,
        description varchar(1000),
        metadata_types_json longtext,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_metadata_standard_dictionary (
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        status varchar(64),
        id varchar(128) not null,
        english_name varchar(256),
        name varchar(256) not null,
        source varchar(1000),
        primary key (id)
    ) engine=InnoDB;

    create table mcp_metadata_standard_dictionary_item (
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        status varchar(64),
        code varchar(128) not null,
        dictionary_id varchar(128) not null,
        source varchar(1000),
        code_description varchar(2000),
        id varchar(255) not null,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_metadata_standard_field (
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        nullable_flag varchar(32),
        repeatable_flag varchar(32),
        data_length varchar(64),
        data_precision varchar(64),
        status varchar(64),
        abbreviation varchar(128),
        data_type varchar(128),
        id varchar(128) not null,
        chinese_name varchar(256) not null,
        english_name varchar(256),
        full_pinyin varchar(512),
        default_value varchar(1000),
        source varchar(1000),
        standard_description varchar(2000),
        value_range varchar(2000),
        primary key (id)
    ) engine=InnoDB;

    create table mcp_metadata_standard_term (
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        status varchar(64) not null,
        abbreviation varchar(128),
        id varchar(128) not null,
        chinese_name varchar(256) not null,
        english_name varchar(256),
        source varchar(1000),
        remark varchar(2000),
        primary key (id)
    ) engine=InnoDB;

    create table mcp_metadata_term_mapping (
        enabled bit not null,
        priority integer not null,
        weight decimal(8,4) not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        match_type varchar(32) not null,
        id varchar(64) not null,
        scenario_id varchar(64) not null,
        normalized_term varchar(128) not null,
        term varchar(128) not null,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_notification_channel_config (
        enabled bit not null,
        max_retries integer not null,
        sms_password_md5 bit,
        smtp_auth_enabled bit,
        smtp_port integer,
        smtp_ssl_enabled bit,
        smtp_starttls_enabled bit,
        timeout_ms integer not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        method varchar(16) not null,
        delivery_mode varchar(32) not null,
        runtime_action varchar(32) not null,
        id varchar(64) not null,
        sms_return_type varchar(64),
        sms_extend_code varchar(128),
        tool_name varchar(128) not null,
        title varchar(200) not null,
        sms_account varchar(300),
        smtp_from varchar(300),
        smtp_host varchar(300),
        smtp_username varchar(300),
        description varchar(1000),
        secret varchar(1000),
        sms_md5password varchar(1000),
        sms_plain_password varchar(1000),
        sms_token varchar(1000),
        smtp_password varchar(1000),
        smtp_ssl_trust varchar(1000),
        cc_receiver varchar(2000),
        default_receiver varchar(2000),
        endpoint_url varchar(2000),
        body_template longtext,
        channel enum ('DINGTALK','EMAIL','SMS','WECHAT_WORK') not null,
        headers_json longtext,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_ops_command_template (
        enabled bit not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        risk_level varchar(32),
        runtime_action varchar(32) not null,
        id varchar(64) not null,
        category varchar(100),
        code varchar(128) not null,
        title varchar(200) not null,
        description varchar(1000),
        command_template varchar(2000) not null,
        governance_json longtext,
        intent_signals_json longtext,
        parameter_schema_json longtext,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_ops_http_endpoint (
        enabled bit not null,
        timeout_ms integer not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        method varchar(16) not null,
        environment varchar(32) not null,
        runtime_action varchar(32) not null,
        technical_type varchar(32),
        category_id varchar(64),
        id varchar(64) not null,
        category varchar(80),
        tool_name varchar(128),
        name varchar(200),
        title varchar(200),
        tags varchar(1000),
        description varchar(1200),
        url_template varchar(2000) not null,
        shared_gateway bit default false not null,
        session_config_json longtext,
        body_template longtext,
        capabilities_json longtext,
        capability_spec_json longtext,
        dependency_spec_json longtext,
        governance_json longtext,
        headers_json longtext,
        input_schema_json longtext,
        output_schema_json longtext,
        routing_labels_json longtext,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_ops_jmx_template (
        enabled bit not null,
        timeout_ms integer not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        risk_level varchar(32) not null,
        runtime_action varchar(32) not null,
        id varchar(64) not null,
        category varchar(100) not null,
        code varchar(128) not null,
        title varchar(200) not null,
        username varchar(200),
        description varchar(1000),
        password varchar(1000),
        service_url varchar(1000) not null,
        intent_signals_json longtext,
        queries_json longtext not null,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_ops_ssh_host (
        command_timeout_ms integer not null,
        connect_timeout_ms integer not null,
        enabled bit not null,
        port integer not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        auth_type varchar(32) not null,
        environment varchar(32) not null,
        runtime_action varchar(32) not null,
        category_id varchar(64),
        id varchar(64) not null,
        tool_name varchar(128),
        name varchar(200),
        title varchar(200),
        username varchar(200) not null,
        host_key_fingerprint varchar(300),
        hostname varchar(300) not null,
        passphrase varchar(1000),
        password varchar(1000),
        tags varchar(1000),
        description varchar(1200),
        allowed_commands_json longtext,
        capabilities_json longtext,
        governance_json longtext,
        private_key longtext,
        routing_labels_json longtext,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_python_environment (
        network_enabled bit not null,
        timeout_seconds integer not null,
        version_number integer not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        cpu_limit varchar(24) not null,
        disk_limit varchar(24) not null,
        memory_limit varchar(24) not null,
        network_policy varchar(24) not null,
        status varchar(24) not null,
        tmpfs_limit varchar(24) not null,
        python_version varchar(32) not null,
        id varchar(64) not null,
        runtime_user varchar(64) not null,
        network_name varchar(128),
        name varchar(160) not null,
        docker_image varchar(300) not null,
        description varchar(1000),
        requirements_json TEXT not null,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_python_runtime_execution (
        exit_code integer,
        duration_ms bigint,
        finished_at datetime(6),
        started_at datetime(6) not null,
        status varchar(24) not null,
        asset_id varchar(64) not null,
        environment_id varchar(64) not null,
        id varchar(64) not null,
        owner_id varchar(64) not null,
        template_id varchar(64),
        tenant_id varchar(64) not null,
        container_id varchar(128),
        stderr longtext,
        stdout longtext,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_python_template_asset (
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        status varchar(24) not null,
        version varchar(40) not null,
        asset_id varchar(64) not null,
        category_id varchar(64),
        environment_id varchar(64) not null,
        id varchar(64) not null,
        owner_id varchar(64) not null,
        source_hash varchar(64) not null,
        tenant_id varchar(64) not null,
        domain varchar(120),
        asset_name varchar(160),
        script_file_name varchar(180),
        template_name varchar(200) not null,
        tool_name varchar(200) not null,
        keywords varchar(1000),
        asset_description varchar(2000),
        description varchar(3000) not null,
        scenario varchar(4000) not null,
        input_schema_json TEXT,
        output_schema_json TEXT,
        source_ciphertext longtext not null,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_redis_cache_config (
        database_index integer not null,
        enabled bit not null,
        max_redirects integer not null,
        ssl_enabled bit not null,
        timeout_millis integer not null,
        updated_at datetime(6) not null,
        mode varchar(32) not null,
        id varchar(64) not null,
        master_name varchar(128),
        sentinel_username varchar(128),
        username varchar(128),
        password varchar(1000),
        sentinel_password varchar(1000),
        nodes_json longtext,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_service (
        enabled bit not null,
        created_at datetime(6) not null,
        last_heartbeat_at datetime(6),
        updated_at datetime(6) not null,
        environment varchar(32) not null,
        status varchar(32) not null,
        id varchar(64) not null,
        service_type varchar(64),
        singleton_scope varchar(64),
        permission_group varchar(128),
        service_token varchar(128) not null,
        name varchar(200) not null,
        endpoint varchar(2000) not null,
        capabilities_json longtext,
        routing_labels_json longtext,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_service_config (
        contract_auto_publish bit not null,
        enabled bit not null,
        proxy_enabled bit not null,
        proxy_port integer,
        timeout_ms integer not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        proxy_type varchar(16) not null,
        protocol varchar(32) not null,
        id varchar(64) not null,
        name varchar(128) not null,
        proxy_username varchar(128),
        tool_discovery_path varchar(256) not null,
        tool_invoke_path varchar(256) not null,
        base_url varchar(512) not null,
        proxy_password varchar(512),
        stdio_command varchar(512),
        auth_token varchar(1024),
        stdio_working_directory varchar(1024),
        custom_headers_json TEXT,
        proxy_host varchar(255),
        stdio_args_json TEXT,
        stdio_env_json TEXT,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_service_config_version (
        contract_auto_publish bit not null,
        enabled bit not null,
        proxy_enabled bit not null,
        proxy_port integer,
        timeout_ms integer not null,
        created_at datetime(6) not null,
        proxy_type varchar(16) not null,
        protocol varchar(32) not null,
        action varchar(64),
        id varchar(64) not null,
        service_id varchar(64) not null,
        name varchar(128) not null,
        proxy_username varchar(128),
        tool_discovery_path varchar(256) not null,
        tool_invoke_path varchar(256) not null,
        base_url varchar(512) not null,
        proxy_password varchar(512),
        stdio_command varchar(512),
        auth_token varchar(1024),
        stdio_working_directory varchar(1024),
        custom_headers_json TEXT,
        proxy_host varchar(255),
        stdio_args_json TEXT,
        stdio_env_json TEXT,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_sql_datasource (
        default_max_rows integer not null,
        default_timeout_seconds integer not null,
        enabled bit not null,
        metadata_auto_refresh_enabled boolean default false not null,
        metadata_refresh_interval_minutes integer default 60 not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        environment varchar(32) not null,
        metadata_scope_type varchar(32) default 'JDBC_DATABASE' not null,
        runtime_action varchar(32) not null,
        category_id varchar(64),
        database_type varchar(64),
        id varchar(64) not null,
        tool_name varchar(128),
        metadata_scope_value varchar(200),
        name varchar(200) not null,
        title varchar(200),
        driver_class varchar(500),
        username varchar(500),
        password varchar(1000),
        description varchar(1200),
        jdbc_url varchar(2000) not null,
        allowed_tables_json longtext,
        allowed_templates_json longtext,
        capabilities_json longtext,
        governance_json longtext,
        routing_labels_json longtext,
        sensitive_fields_json longtext,
        sensitive_tables_json longtext,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_sql_metadata_asset_registry (
        enabled bit not null,
        created_at datetime(6) not null,
        last_indexed_at datetime(6),
        updated_at datetime(6) not null,
        index_status varchar(32),
        refresh_mode varchar(32) not null,
        datasource_id varchar(64) not null,
        id varchar(64) not null,
        database_name varchar(200) not null,
        owner_user varchar(200),
        index_message varchar(1000),
        primary key (id)
    ) engine=InnoDB;

    create table mcp_sql_template (
    sql_test_evidence_json longtext,
    released_capability_id varchar(64),
    publication_version integer,
    publication_state varchar(24),
    publication_lock bigint,
    publication_group_id varchar(64),
    draft_request_digest varchar(64),
    authoring_source_json longtext,
    author_tenant_id varchar(64),
    author_id varchar(64),
        enabled bit not null,
        created_at datetime(6) not null,
        updated_at datetime(6) not null,
        risk_level varchar(32),
        database_type varchar(64),
        datasource_id varchar(64),
        id varchar(64) not null,
        category varchar(100),
        code varchar(128) not null,
        title varchar(200) not null,
        description varchar(1000),
        evidence_policy_json longtext,
        intent_signals_json longtext,
        parameter_schema_json longtext,
        routing_labels_json longtext,
        sql_template longtext not null,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_template_query_binding (
        enabled bit not null,
        created_at datetime(6) not null,
        revision bigint not null,
        updated_at datetime(6) not null,
        subject_type varchar(16) not null,
        domain_code varchar(64) not null,
        id varchar(64) not null,
        role_id varchar(64) not null,
        service_id varchar(64) not null,
        tenant_id varchar(64) not null,
        chinese_alias varchar(128),
        parent_tool_name varchar(128) not null,
        subject_id varchar(128) not null,
        template_keys_json longtext not null,
        optional_template_keys_json longtext,
        primary key (id)
    ) engine=InnoDB;

    create table mcp_tool_alias (
        chinese_alias varchar(128) not null,
        lookup_key varchar(256) not null,
        primary key (lookup_key)
    ) engine=InnoDB;

    create table mcp_trading_calendar_config (
        enabled bit not null,
        updated_at datetime(6) not null,
        datasource_id varchar(64),
        id varchar(64) not null,
        sql_template longtext,
        primary key (id)
    ) engine=InnoDB;

    alter table mcp_api_service_config
       add constraint UK58wcfp0uh0eg4md6y5lt2xbai unique (tool_name);

    alter table mcp_business_category
       add constraint UKd2sqgqf5pbvip12ynibni64cl unique (code);

    alter table mcp_capability
       add constraint uk_mcp_capability_code unique (capability_code);

    alter table mcp_database_query_config
       add constraint UK2mm9rpbyp87c1vybxptacvvfh unique (tool_name);

    alter table mcp_execution_target
       add constraint UK4i47rfmekaw59964we5pvcb30 unique (target_key);

    alter table mcp_metadata_domain
       add constraint UK90mcr2jebg5r4fw9owshha2s4 unique (code);

    alter table mcp_metadata_governance_policy
       add constraint UK298w4a17g1atjl3m0ba352mrf unique (code);

    create index idx_metadata_scenario_domain
       on mcp_metadata_scenario (domain_id);

    alter table mcp_metadata_scenario
       add constraint UK1p937xgxstjdtnw9skv8ulq3w unique (code);

    create index idx_metadata_dictionary_item_dictionary
       on mcp_metadata_standard_dictionary_item (dictionary_id);

    alter table mcp_metadata_standard_dictionary_item
       add constraint uk_metadata_dictionary_code unique (dictionary_id, code);

    create index idx_metadata_term_scenario
       on mcp_metadata_term_mapping (scenario_id);

    alter table mcp_metadata_term_mapping
       add constraint uk_metadata_scenario_term unique (scenario_id, normalized_term);

    alter table mcp_notification_channel_config
       add constraint UK2lqjlk2p72ebl3aqvxharj5k6 unique (tool_name);

    alter table mcp_ops_command_template
       add constraint UKp13u3bdaj5m7326vefdr6ovsv unique (code);

    alter table mcp_ops_http_endpoint
       add constraint UKr9up9dyfyjgefep3o5q72f7a8 unique (tool_name);

    alter table mcp_ops_jmx_template
       add constraint UKim6xi2knbtw17md390ss8gk27 unique (code);

    alter table mcp_ops_ssh_host
       add constraint UK2fg7dh649ibxd7pvb0s7ns66i unique (tool_name);

    create index idx_mcp_python_env_status
       on mcp_python_environment (status, updated_at);

    create index idx_mcp_python_exec_asset
       on mcp_python_runtime_execution (tenant_id, asset_id, started_at);

    create index idx_mcp_python_template_status
       on mcp_python_template_asset (tenant_id, status, updated_at);

    create index idx_mcp_python_template_env
       on mcp_python_template_asset (environment_id, status);

    alter table mcp_python_template_asset
       add constraint UKcj2t45973w6kcst6yb108e5ba unique (tool_name);

    alter table mcp_service
       add constraint UKdcu7wed1qtsnlwoufp2qwyd1t unique (singleton_scope);

    alter table mcp_service
       add constraint UKi7ed5nae4swf4qdm4ajuvdks7 unique (service_token);

    alter table mcp_sql_datasource
       add constraint UK68a7y2mwjehohsbpqlfv85pl unique (tool_name);

    alter table mcp_sql_template
       add constraint UK46shneqbk0h3xgcgi0y01cm1x unique (code);

    alter table mcp_template_query_binding
       add constraint uk_template_query_service_role_domain_subject unique (service_id, role_id, domain_code, subject_type, subject_id);

    alter table mcp_metadata_scenario
       add constraint fk_metadata_scenario_domain
       foreign key (domain_id)
       references mcp_metadata_domain (id);

    alter table mcp_metadata_standard_dictionary_item
       add constraint fk_metadata_dictionary_item
       foreign key (dictionary_id)
       references mcp_metadata_standard_dictionary (id);

    alter table mcp_metadata_term_mapping
       add constraint fk_metadata_term_scenario
       foreign key (scenario_id)
       references mcp_metadata_scenario (id);


-- Modular data capability center
create table mcp_data_capability (
        updated_at datetime(6) not null,
        code varchar(100) not null,
        definition_json longtext not null,
        type enum ('GRAPH','RELATIONAL','TRADING_CALENDAR','TRINO','UNSTRUCTURED') not null,
        primary key (code)
    ) engine=InnoDB;

create table mcp_data_capability_execution (
        preview bit not null,
        duration_ms bigint not null,
        finished_at datetime(6),
        started_at datetime(6) not null,
        status varchar(20) not null,
        id varchar(36) not null,
        capability_code varchar(100) not null,
        error varchar(2000),
        result_json longtext,
        primary key (id)
    ) engine=InnoDB;

create table mcp_data_capability_import (
        dry_run bit not null,
        failed integer not null,
        succeeded integer not null,
        created_at datetime(6) not null,
        id varchar(36) not null,
        results_json longtext not null,
        publication_error varchar(2000),
        primary key (id)
    ) engine=InnoDB;

create table mcp_market_trading_day (
        workday bit,
        date date not null,
        trading bit not null,
        market varchar(32) not null,
        id varchar(80) not null,
        holiday varchar(500),
        primary key (id)
    ) engine=InnoDB;

create index idx_mcp_data_capability_execution on mcp_data_capability_execution (capability_code, started_at);

alter table mcp_market_trading_day
       add constraint UKak5dcqxc34nq15mk5ds510gse unique (market, date);

-- Additive schema parity with the PostgreSQL entity tables.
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
