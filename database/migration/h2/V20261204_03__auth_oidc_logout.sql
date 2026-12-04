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
