-- Existing accounts remain active; their IDs and financial relationships are unchanged.
ALTER TABLE users ADD COLUMN email_verified BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE users ADD COLUMN auth_version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE users ADD COLUMN google_subject VARCHAR(255);
ALTER TABLE users ALTER COLUMN password DROP NOT NULL;
CREATE UNIQUE INDEX ux_users_email_normalized ON users (lower(trim(email)));
CREATE UNIQUE INDEX ux_users_google_subject ON users (google_subject) WHERE google_subject IS NOT NULL;

CREATE TABLE account_tokens (
    token_hash CHAR(64) PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES users(id),
    purpose VARCHAR(16) NOT NULL CHECK (purpose IN ('VERIFY', 'RESET')),
    expires_at TIMESTAMPTZ NOT NULL,
    used_at TIMESTAMPTZ
);
CREATE INDEX ix_account_tokens_user ON account_tokens(user_id);
CREATE TABLE auth_rate_limits (
    bucket_hash CHAR(64) PRIMARY KEY,
    attempts INTEGER NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX ix_auth_rate_limits_expiry ON auth_rate_limits(expires_at);
