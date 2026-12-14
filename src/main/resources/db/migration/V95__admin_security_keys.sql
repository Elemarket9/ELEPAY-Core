-- Optional FIDO2 / WebAuthn security keys for privileged staff accounts (ops_admin, finance_ops).
-- Once an account has an active key, signing in needs password + email code + SMS code + key (or a
-- one-time recovery code). Rows are never deleted: keys and codes are revoked or marked used, so the
-- runtime role needs no DELETE privilege and the history stays auditable.

-- Stable, random WebAuthn user handle per account (never the email or the account id).
ALTER TABLE auth_account ADD COLUMN IF NOT EXISTS webauthn_user_handle BYTEA UNIQUE;

CREATE TABLE IF NOT EXISTS auth_security_key (
    id               UUID PRIMARY KEY,
    account_id       UUID NOT NULL REFERENCES auth_account (id),
    credential_id    BYTEA NOT NULL UNIQUE,
    public_key_cose  BYTEA NOT NULL,
    signature_count  BIGINT NOT NULL DEFAULT 0 CHECK (signature_count >= 0),
    aaguid           BYTEA,
    transports       TEXT,
    nickname         TEXT NOT NULL CHECK (char_length(nickname) BETWEEN 1 AND 60),
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_used_at     TIMESTAMPTZ,
    revoked_at       TIMESTAMPTZ,
    revoked_by       TEXT,
    revoked_reason   TEXT
);
CREATE INDEX IF NOT EXISTS idx_auth_security_key_account_active
    ON auth_security_key (account_id) WHERE revoked_at IS NULL;

-- Pending WebAuthn ceremonies (registration options or a sign-in assertion request), single use.
CREATE TABLE IF NOT EXISTS auth_security_key_ceremony (
    id                 UUID PRIMARY KEY,
    account_id         UUID NOT NULL REFERENCES auth_account (id),
    kind               TEXT NOT NULL CHECK (kind IN ('register', 'login')),
    -- For 'login': the OTP challenge this key step completes.
    login_challenge_id UUID REFERENCES auth_verification_challenge (id),
    request_json       TEXT NOT NULL,
    created_at         TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at         TIMESTAMPTZ NOT NULL,
    consumed_at        TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_auth_sk_ceremony_login
    ON auth_security_key_ceremony (login_challenge_id) WHERE consumed_at IS NULL;

-- One-time recovery codes, shown once in plain text and stored as SHA-256 hashes.
CREATE TABLE IF NOT EXISTS auth_recovery_code (
    id          UUID PRIMARY KEY,
    account_id  UUID NOT NULL REFERENCES auth_account (id),
    code_hash   TEXT NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    used_at     TIMESTAMPTZ,
    revoked_at  TIMESTAMPTZ,
    UNIQUE (account_id, code_hash)
);
CREATE INDEX IF NOT EXISTS idx_auth_recovery_code_account_active
    ON auth_recovery_code (account_id) WHERE used_at IS NULL AND revoked_at IS NULL;

-- Key step of a sign-in challenge: set when the key (or a recovery code) verified.
ALTER TABLE auth_verification_challenge ADD COLUMN IF NOT EXISTS security_key_verified_at TIMESTAMPTZ;
ALTER TABLE auth_verification_challenge ADD COLUMN IF NOT EXISTS security_key_attempts INT NOT NULL DEFAULT 0;
