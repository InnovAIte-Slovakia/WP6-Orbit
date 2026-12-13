-- Personal access tokens may be valid until revoked: a NULL expires_at means "never expires".
-- ck_access_token_expiry (expires_at > created_at) stays: a NULL passes a CHECK, so it keeps guarding
-- dated tokens without blocking never-expiring ones.
--
-- Rollout: deploy this migration together with the updated application (single replica or a brief
-- co-deployment window). An older binary cannot read a NULL expires_at (NullPointerException when
-- mapping the row), so no never-expiring token may be created before every replica runs the new version.

ALTER TABLE access_token ALTER COLUMN expires_at DROP NOT NULL;

COMMENT ON COLUMN access_token.expires_at IS 'Expiry instant; NULL = valid until revoked.';
