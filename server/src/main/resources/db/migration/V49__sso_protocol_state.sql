-- Ephemeral cross-instance OIDC state. Only digests and Flow account references are stored.
CREATE TABLE sso_seen_states (
    state_hash CHAR(64) PRIMARY KEY,
    expires_at BIGINT NOT NULL
);
CREATE INDEX idx_sso_seen_states_expires_at ON sso_seen_states(expires_at);

CREATE TABLE sso_handoffs (
    code_hash CHAR(64) PRIMARY KEY,
    user_id BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    credential_revision BIGINT NOT NULL,
    sso_revision BIGINT NOT NULL,
    provider_hash CHAR(64) NOT NULL,
    bind_hash BYTEA NOT NULL,
    outcome VARCHAR(16) NOT NULL,
    expires_at BIGINT NOT NULL
);
CREATE INDEX idx_sso_handoffs_expires_at ON sso_handoffs(expires_at);
CREATE INDEX idx_sso_handoffs_user_id ON sso_handoffs(user_id);
