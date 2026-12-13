-- Orbit database, baseline.
-- Personal access tokens: users create tokens for scripts/CI as an alternative to a Keycloak JWT.
-- Only the SHA-256 hash of a token is stored; the token itself is shown once and never persisted.
--
-- NEVER edit this file after it has been applied anywhere. Add V2__... for changes, and keep each
-- migration backward compatible with the previous application version (rolling updates).

CREATE TABLE access_token (
    id                   UUID         PRIMARY KEY,
    owner_sub            VARCHAR(100) NOT NULL,
    owner_username       VARCHAR(255) NOT NULL,
    name                 VARCHAR(60)  NOT NULL,
    token_hash           CHAR(64)     NOT NULL,
    display_prefix       VARCHAR(16)  NOT NULL,
    scopes               TEXT[]       NOT NULL DEFAULT '{}',
    owner_roles_snapshot TEXT[]       NOT NULL DEFAULT '{}',
    created_at           TIMESTAMPTZ  NOT NULL,
    expires_at           TIMESTAMPTZ  NOT NULL,
    last_used_at         TIMESTAMPTZ,
    rotated_at           TIMESTAMPTZ,
    CONSTRAINT uq_access_token_hash   UNIQUE (token_hash),
    CONSTRAINT ck_access_token_expiry CHECK (expires_at > created_at)
);

-- One name per user, case-insensitive.
CREATE UNIQUE INDEX uq_access_token_owner_name ON access_token (owner_sub, lower(name));
CREATE INDEX idx_access_token_owner   ON access_token (owner_sub);
CREATE INDEX idx_access_token_expires ON access_token (expires_at);

COMMENT ON TABLE  access_token            IS 'Personal access tokens. Only the SHA-256 hash of a token is stored.';
COMMENT ON COLUMN access_token.token_hash IS 'Hex SHA-256 of the full token; the token itself is never stored.';
COMMENT ON COLUMN access_token.scopes     IS 'Granted scopes, e.g. manage:read, manage:write. Capped by the owner roles at creation.';
