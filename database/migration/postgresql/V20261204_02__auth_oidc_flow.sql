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
