CREATE TABLE IF NOT EXISTS sys_open_page_app (
    app_code VARCHAR(64) PRIMARY KEY,
    app_id VARCHAR(64) NOT NULL UNIQUE,
    secret_hash VARCHAR(64) NOT NULL,
    config_json TEXT NOT NULL,
    revision BIGINT NOT NULL
);
CREATE TABLE IF NOT EXISTS sys_open_page_session (
    session_id VARCHAR(64) PRIMARY KEY,
    resume_hash VARCHAR(64) NOT NULL UNIQUE,
    token_hash VARCHAR(64) NOT NULL UNIQUE,
    app_code VARCHAR(64) NOT NULL,
    revision BIGINT NOT NULL,
    expires_at BIGINT NOT NULL,
    resume_until BIGINT NOT NULL,
    FOREIGN KEY (app_code) REFERENCES sys_open_page_app (app_code)
);
