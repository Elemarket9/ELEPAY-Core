CREATE TABLE restaurant_waiter_invite (
    id uuid PRIMARY KEY,
    merchant_id uuid NOT NULL REFERENCES merchant(id),
    branch_id uuid NOT NULL REFERENCES merchant_branch(id),
    recipient_email text NOT NULL,
    token_hash text NOT NULL UNIQUE,
    issued_by text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    expires_at timestamptz NOT NULL,
    redeemed_at timestamptz,
    revoked_at timestamptz,
    CHECK (expires_at > created_at),
    CHECK (redeemed_at IS NULL OR revoked_at IS NULL)
);
CREATE INDEX restaurant_waiter_invite_recipient_idx
    ON restaurant_waiter_invite (merchant_id, recipient_email)
    WHERE redeemed_at IS NULL AND revoked_at IS NULL;
