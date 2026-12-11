-- Intent intake only. A row is not a reservation, proof of identity, or payable claim.
CREATE TABLE ghana_card_claim_intent (
    id UUID PRIMARY KEY,
    merchant_id UUID NOT NULL REFERENCES merchant(id),
    client_reference UUID NOT NULL,
    identity_key_version INTEGER NOT NULL CHECK (identity_key_version > 0),
    recipient_tag BYTEA NOT NULL CHECK (octet_length(recipient_tag) = 32),
    amount_pesewas BIGINT NOT NULL CHECK (amount_pesewas > 0),
    expires_at TIMESTAMPTZ NOT NULL CHECK (isfinite(expires_at)),
    created_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    UNIQUE (merchant_id, client_reference),
    CHECK (expires_at > created_at)
);
