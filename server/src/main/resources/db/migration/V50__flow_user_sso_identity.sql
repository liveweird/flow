-- Approval is specific to an email, including when an older app changes the users row.
-- The binding is reserved even when approval is revoked or the user is soft-deleted.
ALTER TABLE users
    ADD COLUMN sso_approved_email VARCHAR(254),
    ADD COLUMN sso_issuer VARCHAR(512),
    ADD COLUMN sso_subject VARCHAR(255),
    ADD COLUMN sso_revision BIGINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT ck_users_sso_identity_pair CHECK ((sso_issuer IS NULL) = (sso_subject IS NULL));

CREATE UNIQUE INDEX uq_users_sso_identity ON users (sso_issuer, sso_subject);
