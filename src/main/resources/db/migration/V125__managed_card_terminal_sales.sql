CREATE TABLE pos_managed_card_sale (
    id uuid PRIMARY KEY,
    order_id uuid NOT NULL REFERENCES pos_order(id),
    start_key uuid NOT NULL,
    merchant_id uuid NOT NULL REFERENCES merchant(id),
    terminal_id uuid NOT NULL REFERENCES pos_terminal(id),
    account_key text NOT NULL,
    amount bigint NOT NULL CHECK (amount > 0),
    currency varchar(3) NOT NULL,
    state text NOT NULL CHECK (state IN ('WAITING', 'DECLINED', 'RECORDED', 'REVIEW')),
    provider_reference varchar(128),
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (order_id, start_key)
);
CREATE UNIQUE INDEX pos_managed_card_sale_one_open
    ON pos_managed_card_sale (order_id) WHERE state IN ('WAITING', 'REVIEW');
