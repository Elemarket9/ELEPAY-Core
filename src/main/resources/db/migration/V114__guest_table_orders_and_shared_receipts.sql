-- A table's QR code opens the menu. Only a hash of its code is kept; making a new one ends the old one.
CREATE TABLE restaurant_table_link (
    table_id     uuid PRIMARY KEY REFERENCES restaurant_table(id) ON DELETE CASCADE,
    merchant_id  uuid NOT NULL REFERENCES merchant(id),
    token_hash   varchar(64) NOT NULL UNIQUE,
    created_by   text NOT NULL,
    created_at   timestamptz NOT NULL DEFAULT now()
);

-- What a guest asked for. It is only a request: a waiter accepts it before the kitchen or the bill sees it.
CREATE TABLE restaurant_guest_request (
    id           uuid PRIMARY KEY,
    merchant_id  uuid NOT NULL REFERENCES merchant(id),
    table_id     uuid NOT NULL REFERENCES restaurant_table(id) ON DELETE CASCADE,
    client_key   varchar(64) NOT NULL,
    items        jsonb NOT NULL,
    total_pesewas bigint NOT NULL CHECK (total_pesewas >= 0),
    status       varchar(16) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'ACCEPTED', 'DECLINED')),
    order_id     uuid REFERENCES pos_order(id),
    created_at   timestamptz NOT NULL DEFAULT now(),
    expires_at   timestamptz NOT NULL,
    decided_by   text,
    decided_at   timestamptz,
    UNIQUE (table_id, client_key)
);
CREATE INDEX idx_guest_request_waiting ON restaurant_guest_request (merchant_id, created_at) WHERE status = 'PENDING';

-- The code in a receipt link the cashier shares with the customer.
ALTER TABLE pos_receipt ADD COLUMN public_token varchar(64) UNIQUE;
