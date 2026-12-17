-- A private, bounded-lifetime SMS queue. Payer phone and text are never in merchant webhook payloads.
CREATE TABLE checkout_payment_receipt_sms (
    checkout_id UUID PRIMARY KEY REFERENCES checkout(id) ON DELETE CASCADE,
    event_id UUID NOT NULL UNIQUE,
    recipient TEXT,
    body TEXT,
    status TEXT NOT NULL DEFAULT 'pending' CHECK (status IN ('pending', 'accepted', 'expired')),
    attempts INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_token UUID,
    accepted_at TIMESTAMPTZ,
    CHECK ((status = 'pending' AND recipient IS NOT NULL AND body IS NOT NULL)
        OR (status <> 'pending' AND recipient IS NULL AND body IS NULL AND lease_token IS NULL))
);
CREATE INDEX checkout_payment_receipt_sms_ready ON checkout_payment_receipt_sms (next_attempt_at)
    WHERE status = 'pending';
