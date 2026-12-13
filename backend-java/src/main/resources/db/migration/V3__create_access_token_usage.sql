-- Durable, append-only journal of personal access token (PAT) usage: one row per request that carried
-- an orbpat_ bearer. Rows of a valid token carry token_id/owner_sub; a request with an unknown,
-- rotated, expired or deleted token (401) is journaled with token_id/owner_sub NULL and the display
-- prefix that the access_token.used_denied log line emits.
--
-- token_id is a SOFT reference on purpose (no foreign key): rotating or deleting a token must never
-- remove its journal rows. Metadata only: no bodies, no IP or other source addressing.
-- Retention is enforced by a scheduled purge (orbit.access-tokens.usage-audit.retention-days).
--
-- Rollout: purely additive (new table), safe with an older application version still running.

CREATE TABLE access_token_usage (
    id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    token_id       UUID         NULL,
    owner_sub      VARCHAR(100) NULL,
    display_prefix VARCHAR(16)  NULL,
    method         TEXT         NOT NULL,
    path           TEXT         NOT NULL,
    http_status    INTEGER      NOT NULL,
    ts             TIMESTAMPTZ  NOT NULL
);

CREATE INDEX idx_access_token_usage_token_ts ON access_token_usage (token_id, ts);
CREATE INDEX idx_access_token_usage_owner ON access_token_usage (owner_sub);

COMMENT ON TABLE access_token_usage IS 'Append-only PAT usage journal (metadata only, no IP). Purged after the configured retention.';
COMMENT ON COLUMN access_token_usage.token_id IS 'Soft reference to access_token.id (no FK); NULL for a denied (401) request.';
COMMENT ON COLUMN access_token_usage.owner_sub IS 'Token owner (Keycloak subject); NULL for a denied (401) request.';
COMMENT ON COLUMN access_token_usage.display_prefix IS 'Presented token prefix (same as the used_denied log line); only set for denied requests.';
COMMENT ON COLUMN access_token_usage.http_status IS 'Final HTTP status of the request (401 for a denied token).';
