-- Tap to pay by phone: the customer taps their own phone on an NFC tag at the till and the till's live bill
-- opens in ELEPAY checkout. The tag holds only a public web address; it never holds an amount or a card.

-- One NFC tag per till. tag_token is the random part of the address written on the tag.
CREATE TABLE pos_tap_point (
    id              uuid PRIMARY KEY,
    merchant_id     uuid NOT NULL REFERENCES merchant(id),
    terminal_id     uuid NOT NULL REFERENCES pos_terminal(id),
    tag_token       varchar(64) NOT NULL UNIQUE,
    status          varchar(16) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'REVOKED')),
    created_by      varchar(200) NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),
    revoked_at      timestamptz,
    last_tapped_at  timestamptz
);
CREATE UNIQUE INDEX uq_pos_tap_point_active_terminal ON pos_tap_point(terminal_id) WHERE status = 'ACTIVE';

-- The bill a till is currently showing to the next phone that taps. At most one is live per tag.
CREATE TABLE pos_tap_session (
    id               uuid PRIMARY KEY,
    tap_point_id     uuid NOT NULL REFERENCES pos_tap_point(id),
    order_id         uuid NOT NULL REFERENCES pos_order(id),
    split_key        varchar(64),
    checkout_ref     varchar(64) NOT NULL,
    status           varchar(16) NOT NULL DEFAULT 'READY' CHECK (status IN ('READY', 'REPLACED')),
    armed_by         varchar(200) NOT NULL,
    created_at       timestamptz NOT NULL DEFAULT now(),
    expires_at       timestamptz NOT NULL,
    first_tapped_at  timestamptz,
    tap_count        int NOT NULL DEFAULT 0
);
CREATE UNIQUE INDEX uq_pos_tap_session_ready ON pos_tap_session(tap_point_id) WHERE status = 'READY';
CREATE INDEX idx_pos_tap_session_order ON pos_tap_session(order_id, created_at DESC);
