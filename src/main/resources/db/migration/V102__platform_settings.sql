-- Business settings (tax bands, KYC tier limits, loyalty rates, risk thresholds, batch limits) are managed by
-- operations administrators in the console, not in the environment. The code holds each default; a value
-- here overrides it. Changes arrive only through maker-checker (PLATFORM_SETTING_CHANGE) and keep a full history.
CREATE TABLE platform_setting (
    key         text PRIMARY KEY CHECK (key ~ '^[a-z0-9_.]{3,120}$'),
    value       text NOT NULL CHECK (length(value) <= 2000),
    version     integer NOT NULL CHECK (version > 0),
    updated_by  text NOT NULL,
    updated_at  timestamptz NOT NULL DEFAULT now()
);

CREATE TABLE platform_setting_history (
    id          uuid PRIMARY KEY,
    key         text NOT NULL,
    version     integer NOT NULL CHECK (version > 0),
    old_value   text,
    new_value   text NOT NULL,
    changed_by  text NOT NULL,
    proposed_by text,
    proposal_id uuid,
    reason      text,
    changed_at  timestamptz NOT NULL DEFAULT now(),
    UNIQUE (key, version)
);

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
        'PLATFORM_SETTING_CHANGE'
    ));

-- The change history is an audit trail: append-only. Settings are only ever replaced, never deleted.
CREATE TRIGGER platform_setting_history_append_only
    BEFORE UPDATE OR DELETE OR TRUNCATE ON platform_setting_history
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();
CREATE TRIGGER platform_setting_no_delete
    BEFORE DELETE OR TRUNCATE ON platform_setting
    FOR EACH STATEMENT EXECUTE FUNCTION reject_ledger_mutation();
