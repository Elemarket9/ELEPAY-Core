-- Which connection carries each kind of payment. Until now rail_route_config was edited directly in the database and
-- fed only a lookup; live payments ignored it. This table directs live payments, so it starts empty (each network then
-- uses the connection of the same name, as before) and changes only through maker-checker (PAYMENT_ROUTE_CHANGE).
-- rail_route_config is no longer read; its rows are kept and deliberately not copied, because nobody approved them.
CREATE TABLE payment_route (
    channel      varchar(16) NOT NULL CHECK (channel IN ('momo', 'card', 'bank', 'ghqr')),
    network      varchar(32) NOT NULL CHECK (network ~ '^[a-z0-9][a-z0-9_-]{0,31}$'),
    main_rail    varchar(64) NOT NULL CHECK (main_rail <> 'sandbox'),
    backup_rail  varchar(64) CHECK (backup_rail <> 'sandbox' AND backup_rail <> main_rail),
    cost_bps     integer NOT NULL CHECK (cost_bps BETWEEN 0 AND 10000),
    cost_fixed   bigint NOT NULL CHECK (cost_fixed BETWEEN 0 AND 1000000),
    enabled      boolean NOT NULL,
    version      integer NOT NULL CHECK (version > 0),
    updated_by   text NOT NULL,
    updated_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (channel, network)
);

CREATE TABLE payment_route_history (
    id           uuid PRIMARY KEY,
    channel      varchar(16) NOT NULL,
    network      varchar(32) NOT NULL,
    version      integer NOT NULL CHECK (version > 0),
    main_rail    varchar(64) NOT NULL,
    backup_rail  varchar(64),
    cost_bps     integer NOT NULL,
    cost_fixed   bigint NOT NULL,
    enabled      boolean NOT NULL,
    approved_by  text NOT NULL,
    proposed_by  text NOT NULL,
    proposal_id  uuid,
    reason       text,
    changed_at   timestamptz NOT NULL DEFAULT now(),
    UNIQUE (channel, network, version)
);

CREATE TRIGGER payment_route_history_append_only
    BEFORE UPDATE OR DELETE OR TRUNCATE ON payment_route_history
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER payment_route_no_delete
    BEFORE DELETE OR TRUNCATE ON payment_route
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();

ALTER TABLE maker_checker_proposal DROP CONSTRAINT IF EXISTS maker_checker_proposal_action_type_check;
ALTER TABLE maker_checker_proposal ADD CONSTRAINT maker_checker_proposal_action_type_check
    CHECK (action_type IN (
        'LARGE_PAYOUT',
        'ESCROW_RELEASE',
        'FORCE_SETTLEMENT',
        'DISPUTE_RESOLUTION',
        'SETTLEMENT_RULE_CHANGE',
        'FEE_SCHEDULE_CHANGE',
        'DESTINATION_OPS_VERIFY',
        'KILL_SWITCH_CHANGE',
        'VELOCITY_CEILING_CHANGE',
        'PHONE_CHANGE',
        'CUSTODIAN_CONFIG',
        'MODULE_ENABLE',
        'MERCHANT_UNFREEZE',
        'REVENUE_SWEEP',
        'OPERATING_ACCOUNT_REGISTER',
        'KYC_TIER_CHANGE',
        'PLATFORM_SETTING_CHANGE',
        'PAYMENT_ROUTE_CHANGE'
    ));
