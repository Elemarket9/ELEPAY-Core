CREATE TABLE temporary_bank_account_attempt (
    rail_tx_id uuid PRIMARY KEY REFERENCES rail_transaction(id),
    rail varchar(64) NOT NULL,
    requested_expires_at timestamptz NOT NULL,
    assignment_id varchar(128),
    bank_name varchar(100),
    account_name varchar(120),
    account_number varchar(34),
    expires_at timestamptz,
    UNIQUE (rail, assignment_id),
    UNIQUE (rail, account_number),
    CHECK (expires_at IS NULL OR expires_at <= requested_expires_at),
    CHECK ((assignment_id IS NULL AND bank_name IS NULL AND account_name IS NULL
            AND account_number IS NULL AND expires_at IS NULL)
        OR (assignment_id IS NOT NULL AND bank_name IS NOT NULL AND account_name IS NOT NULL
            AND account_number ~ '^[0-9]{6,34}$' AND expires_at IS NOT NULL))
);

CREATE TABLE temporary_bank_account_credit (
    rail varchar(64) NOT NULL,
    credit_id varchar(128) NOT NULL,
    rail_tx_id uuid NOT NULL REFERENCES temporary_bank_account_attempt(rail_tx_id),
    amount bigint NOT NULL CHECK (amount > 0),
    currency varchar(3) NOT NULL,
    credited_at timestamptz NOT NULL,
    disposition varchar(20) NOT NULL CHECK (disposition IN ('checkout', 'suspense', 'reconciliation')),
    PRIMARY KEY (rail, credit_id)
);

CREATE INDEX temporary_bank_account_credit_attempt ON temporary_bank_account_credit (rail_tx_id);

ALTER TABLE payment_attempt DROP CONSTRAINT payment_attempt_method_check;
ALTER TABLE payment_attempt ADD CONSTRAINT payment_attempt_method_check
    CHECK (method IN ('wallet', 'momo', 'card', 'ghqr', 'bank'));
ALTER TABLE checkout DROP CONSTRAINT checkout_payment_method_check;
ALTER TABLE checkout ADD CONSTRAINT checkout_payment_method_check
    CHECK (payment_method IS NULL OR payment_method IN ('wallet', 'momo', 'card', 'ghqr', 'bank'));
