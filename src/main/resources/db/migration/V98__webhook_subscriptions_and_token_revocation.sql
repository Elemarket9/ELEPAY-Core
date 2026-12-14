-- Bug-hunt II, W2: webhook subscriptions are now enforced at fan-out.
-- The old default list named events the platform never published (payment.failed, payout.completed,
-- refund.created, mandate.active), so enforcing it as stored would silently cut merchants off.
-- Endpoints still on the old default (in any order) move to "every event", which is what they received.
UPDATE webhook_endpoint
SET event_types = '{*}'
WHERE event_types @> '{checkout.paid,payment.failed,payout.completed,refund.created,mandate.active}'
  AND event_types <@ '{checkout.paid,payment.failed,payout.completed,refund.created,mandate.active}';

-- Custom lists keep their intent: each phantom name becomes the group it stood for.
UPDATE webhook_endpoint
SET event_types = array_replace(array_replace(array_replace(array_replace(event_types,
        'refund.created', 'refund.*'), 'mandate.active', 'mandate.*'),
        'payment.failed', 'checkout.*'), 'payout.completed', 'payout.*')
WHERE event_types && '{refund.created,mandate.active,payment.failed,payout.completed}';

ALTER TABLE webhook_endpoint ALTER COLUMN event_types SET DEFAULT '{*}';

-- Bug-hunt II, S1: "revoke every token issued before T" for a user or subject, kept in Postgres so a Redis
-- restart or flush cannot bring back tokens of a suspended, downgraded or password-reset user.
CREATE TABLE auth_token_revocation (
    subject_key    text        PRIMARY KEY,
    revoked_before timestamptz NOT NULL,
    updated_at     timestamptz NOT NULL DEFAULT now()
);
