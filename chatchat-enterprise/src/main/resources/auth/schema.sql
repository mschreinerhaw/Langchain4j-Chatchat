CREATE TABLE IF NOT EXISTS sys_auth_policy (
    id INTEGER PRIMARY KEY,
    mode VARCHAR(16) NOT NULL,
    local_allowed BOOLEAN NOT NULL,
    default_provider VARCHAR(64),
    landing_path VARCHAR(200) NOT NULL
);
CREATE TABLE IF NOT EXISTS sys_auth_provider (
    code VARCHAR(64) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    draft TEXT NOT NULL,
    revision BIGINT NOT NULL,
    tested_revision BIGINT,
    tested_at BIGINT,
    test_passed BOOLEAN,
    active_revision BIGINT,
    enabled BOOLEAN NOT NULL
);
CREATE TABLE IF NOT EXISTS sys_auth_config_history (
    provider_code VARCHAR(64) NOT NULL,
    revision BIGINT NOT NULL,
    config_json TEXT NOT NULL,
    published_at BIGINT NOT NULL,
    actor_id VARCHAR(64) NOT NULL,
    PRIMARY KEY (provider_code, revision)
);
CREATE TABLE IF NOT EXISTS sys_user_identity (
    id VARCHAR(36) PRIMARY KEY,
    provider_code VARCHAR(64) NOT NULL,
    external_id_hash VARCHAR(64) NOT NULL,
    external_user_id VARCHAR(255) NOT NULL,
    local_user_id VARCHAR(64) NOT NULL,
    enabled BOOLEAN NOT NULL,
    last_login_at BIGINT,
    UNIQUE (provider_code, external_id_hash)
);
CREATE TABLE IF NOT EXISTS sys_auth_replay (
    credential_hash VARCHAR(64) PRIMARY KEY,
    expires_at BIGINT NOT NULL
);
CREATE TABLE IF NOT EXISTS sys_auth_session (
    token_hash VARCHAR(64) PRIMARY KEY,
    identity_id VARCHAR(36) NOT NULL,
    local_user_id VARCHAR(64) NOT NULL,
    provider_code VARCHAR(64) NOT NULL,
    expires_at BIGINT NOT NULL
);
CREATE TABLE IF NOT EXISTS sys_auth_oidc_flow (
    state_hash VARCHAR(64) PRIMARY KEY,
    provider_code VARCHAR(64) NOT NULL,
    revision BIGINT NOT NULL,
    browser_challenge VARCHAR(43) NOT NULL,
    pkce_verifier VARCHAR(43) NOT NULL,
    nonce VARCHAR(43) NOT NULL,
    actor_id VARCHAR(64),
    expires_at BIGINT NOT NULL
);
CREATE TABLE IF NOT EXISTS sys_auth_oidc_session (
    token_hash VARCHAR(64) PRIMARY KEY,
    provider_code VARCHAR(64) NOT NULL,
    subject_hash VARCHAR(64) NOT NULL,
    sid_hash VARCHAR(64),
    FOREIGN KEY (token_hash) REFERENCES sys_auth_session (token_hash) ON DELETE CASCADE
);
CREATE TABLE IF NOT EXISTS sys_auth_oidc_logout (
    provider_code VARCHAR(64) NOT NULL,
    target_hash VARCHAR(64) NOT NULL,
    received_at BIGINT NOT NULL,
    PRIMARY KEY (provider_code, target_hash)
);
